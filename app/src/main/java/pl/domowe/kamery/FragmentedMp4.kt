// Shinobi writes recordings as fragmented MP4: hundreds of small pieces, each with its own index.
// VLC visits every piece before it starts, which takes many seconds over a network.
// This file collects those indexes and builds one ordinary MP4 header out of them. Put in front of
// the untouched recording, it makes a normal MP4 that starts and seeks at once.
package pl.domowe.kamery

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService

// A file that can be read at any position; must allow reads from several threads at once.
interface RandomReader {
    val size: Long

    // Returns fewer bytes than asked only at the end of the file.
    fun read(offset: Long, length: Int): ByteArray
}

// Enough for the file header, and for one piece's index plus the header of the data behind it.
private const val HEAD_BYTES = 64 * 1024
private const val MOOF_BYTES = 4 * 1024

// Returns the header to put before the whole recording, or null if the file is not a fragmented MP4.
// pool: used to fetch many indexes at once. Throws IOException with a message for the user.
fun buildMp4Header(reader: RandomReader, pool: ExecutorService): ByteArray? = try {
    val top = readTop(reader)
    if (top == null) {
        null
    } else {
        val tracks = parseTracks(top.moov)
        if (tracks.isEmpty()) error("No tracks in the recording")
        val moofs = indexedMoofs(reader, top.firstMoof, pool) ?: walkMoofs(reader, top.firstMoof)
        moofs.forEach { addSamples(it, tracks) }
        if (tracks.all { it.sizes.isEmpty() }) throw IOException("Nagranie jest puste")
        // Positions shift by the header's own length, which does not depend on their values.
        val length = writeHeader(top, tracks, reader.size, 0).size
        writeHeader(top, tracks, reader.size, length.toLong())
    }
} catch (e: RuntimeException) {
    // Out-of-range reads and similar: the file does not have the expected structure.
    throw IOException("Nagranie jest uszkodzone", e)
}

// type and the position of the box's content; end is the first byte after the box.
private class Box(val type: String, val start: Int, val content: Int, val end: Int)

private class Top(val ftyp: ByteArray, val moov: ByteArray, val firstMoof: Long)

private class Moof(val offset: Long, val data: ByteArray, val next: Long)

private class Track(val id: Int, val trak: ByteArray) {
    var timescale = 0L
    var defaultDuration = 0
    var defaultSize = 0
    var defaultFlags = 0

    // One entry per sample.
    val durations = ArrayList<Int>()
    val sizes = ArrayList<Int>()
    val timeOffsets = ArrayList<Int>()
    val sync = ArrayList<Boolean>()

    // One entry per run of neighbouring samples.
    val chunkOffsets = ArrayList<Long>()
    val chunkSamples = ArrayList<Int>()
    var totalDuration = 0L
}

private fun boxes(data: ByteArray, from: Int, to: Int): List<Box> {
    val buffer = ByteBuffer.wrap(data)
    val result = ArrayList<Box>()
    var pos = from
    while (pos + 8 <= to) {
        val length = buffer.getInt(pos)
        if (length < 8 || length > to - pos) error("Bad box size at $pos")
        result += Box(String(data, pos + 4, 4, Charsets.ISO_8859_1), pos, pos + 8, pos + length)
        pos += length
    }
    return result
}

private fun boxes(data: ByteArray, parent: Box) = boxes(data, parent.content, parent.end)

private fun List<Box>.named(type: String) = first { it.type == type }

// Length and type of the box at pos; supports 64-bit lengths and "until the end of the file" (0).
private fun boxLength(data: ByteArray, pos: Int, remaining: Long): Long {
    val buffer = ByteBuffer.wrap(data)
    val length = when (val short = buffer.getInt(pos).toLong() and 0xFFFFFFFFL) {
        0L -> remaining
        1L -> buffer.getLong(pos + 8)
        else -> short
    }
    if (length < 8) error("Bad box size")
    return length
}

private fun boxType(data: ByteArray, pos: Int) = String(data, pos + 4, 4, Charsets.ISO_8859_1)

private fun readTop(reader: RandomReader): Top? {
    val head = reader.read(0, HEAD_BYTES)
    var ftyp: ByteArray? = null
    var moov: ByteArray? = null
    var pos = 0
    while (pos + 16 <= head.size) {
        val type = boxType(head, pos)
        if (type == "moof") {
            return Top(ftyp ?: return null, moov ?: return null, pos.toLong())
        }
        val length = boxLength(head, pos, reader.size - pos)
        // A moov this big means a normal file with a full index, which VLC opens quickly by itself.
        if (length > head.size - pos) return null
        when (type) {
            "ftyp" -> ftyp = head.copyOfRange(pos, pos + length.toInt())
            "moov" -> moov = head.copyOfRange(pos, pos + length.toInt())
        }
        pos += length.toInt()
    }
    return null
}

private fun parseTracks(moov: ByteArray): List<Track> {
    val buffer = ByteBuffer.wrap(moov)
    val children = boxes(moov, 8, moov.size)
    val tracks = children.filter { it.type == "trak" }.map { trak ->
        val parts = boxes(moov, trak)
        val tkhd = parts.named("tkhd")
        val mdhd = boxes(moov, parts.named("mdia")).named("mdhd")
        val id = buffer.getInt(tkhd.content + if (moov[tkhd.content].toInt() == 1) 20 else 12)
        Track(id, moov.copyOfRange(trak.start, trak.end)).apply {
            timescale = buffer.getInt(
                mdhd.content + if (moov[mdhd.content].toInt() == 1) 20 else 12,
            ).toLong() and 0xFFFFFFFFL
        }
    }
    val mvex = children.firstOrNull { it.type == "mvex" } ?: return tracks
    boxes(moov, mvex).filter { it.type == "trex" }.forEach { trex ->
        tracks.find { it.id == buffer.getInt(trex.content + 4) }?.apply {
            defaultDuration = buffer.getInt(trex.content + 12)
            defaultSize = buffer.getInt(trex.content + 16)
            defaultFlags = buffer.getInt(trex.content + 20)
        }
    }
    return tracks
}

// Reads one piece's index; null when the recording ends before the piece is complete.
private fun readMoof(reader: RandomReader, offset: Long): Moof? {
    var data = reader.read(offset, MOOF_BYTES)
    if (data.size < 16 || boxType(data, 0) != "moof") return null
    val length = boxLength(data, 0, reader.size - offset).toInt()
    if (length + 16 > data.size) data = reader.read(offset, length + 16)
    if (data.size < length + 16 || boxType(data, length) != "mdat") return null
    val next = offset + length + boxLength(data, length, reader.size - offset - length)
    return if (next > reader.size) null else Moof(offset, data.copyOf(length), next)
}

// Fast way: finished recordings end with a list of all pieces, so they can be read in parallel.
// Returns null when the list is missing or incomplete.
private fun indexedMoofs(reader: RandomReader, first: Long, pool: ExecutorService): List<Moof>? {
    if (reader.size < 16) return null
    val tail = reader.read(reader.size - 16, 16)
    if (tail.size < 16 || boxType(tail, 0) != "mfro") return null
    val length = ByteBuffer.wrap(tail).getInt(12)
    if (length < 24 || length > reader.size || length > 16 * 1024 * 1024) return null
    val start = reader.size - length
    val mfra = reader.read(start, length)
    if (mfra.size < length || boxType(mfra, 0) != "mfra") return null

    val offsets = boxes(mfra, 8, length).filter { it.type == "tfra" }
        .flatMap { tfraOffsets(mfra, it) }.distinct().sorted()
    if (offsets.firstOrNull() != first) return null
    val moofs = offsets.map { pool.submit(Callable { readMoof(reader, it) }) }.map {
        try {
            it.get() ?: return null
        } catch (e: ExecutionException) {
            throw e.cause ?: e
        }
    }
    // Every piece must begin where the previous one ends, otherwise the list skipped some.
    val complete = moofs.zipWithNext().all { (a, b) -> a.next == b.offset } &&
        moofs.last().next == start
    return if (complete) moofs else null
}

private fun tfraOffsets(data: ByteArray, tfra: Box): List<Long> {
    val buffer = ByteBuffer.wrap(data)
    val long = data[tfra.content].toInt() == 1
    val sizes = buffer.getInt(tfra.content + 8)
    val numbers = (sizes shr 4 and 3) + (sizes shr 2 and 3) + (sizes and 3) + 3
    val entry = (if (long) 16 else 8) + numbers
    return List(buffer.getInt(tfra.content + 12)) { i ->
        val pos = tfra.content + 16 + i * entry
        if (long) buffer.getLong(pos + 8) else buffer.getInt(pos + 4).toLong() and 0xFFFFFFFFL
    }
}

// Slow way, one piece after another: for a recording that is still being written.
private fun walkMoofs(reader: RandomReader, first: Long): List<Moof> =
    generateSequence(readMoof(reader, first)) { readMoof(reader, it.next) }.toList()

private fun addSamples(moof: Moof, tracks: List<Track>) {
    val data = moof.data
    val buffer = ByteBuffer.wrap(data)
    boxes(data, 8, data.size).filter { it.type == "traf" }.forEach { traf ->
        val parts = boxes(data, traf)
        val tfhd = parts.named("tfhd")
        val track = tracks.find { it.id == buffer.getInt(tfhd.content + 4) } ?: return@forEach
        val flags = buffer.getInt(tfhd.content) and 0xFFFFFF
        var pos = tfhd.content + 8
        var base = moof.offset
        if (flags and 0x1 != 0) {
            base = buffer.getLong(pos)
            pos += 8
        }
        if (flags and 0x2 != 0) pos += 4
        var duration = track.defaultDuration
        var size = track.defaultSize
        var sampleFlags = track.defaultFlags
        if (flags and 0x8 != 0) { duration = buffer.getInt(pos); pos += 4 }
        if (flags and 0x10 != 0) { size = buffer.getInt(pos); pos += 4 }
        if (flags and 0x20 != 0) sampleFlags = buffer.getInt(pos)

        parts.firstOrNull { it.type == "tfdt" }?.let { tfdt ->
            val time = if (data[tfdt.content].toInt() == 1) buffer.getLong(tfdt.content + 4)
            else buffer.getInt(tfdt.content + 4).toLong() and 0xFFFFFFFFL
            fillGap(track, time)
        }

        var dataPos = base
        parts.filter { it.type == "trun" }.forEach { trun ->
            dataPos = addRun(track, buffer, trun, base, dataPos, duration, size, sampleFlags)
        }
    }
}

// The camera skipped some time between pieces: show the last picture longer, to keep sound in sync.
private fun fillGap(track: Track, time: Long) {
    val gap = time - track.totalDuration
    if (gap <= 0 || track.durations.isEmpty() || gap > Int.MAX_VALUE / 2) return
    track.durations[track.durations.lastIndex] += gap.toInt()
    track.totalDuration += gap
}

// Adds one run of samples and returns the position just after its data.
private fun addRun(
    track: Track,
    buffer: ByteBuffer,
    trun: Box,
    base: Long,
    previousEnd: Long,
    defaultDuration: Int,
    defaultSize: Int,
    defaultFlags: Int,
): Long {
    val flags = buffer.getInt(trun.content) and 0xFFFFFF
    val count = buffer.getInt(trun.content + 4)
    var pos = trun.content + 8
    var dataPos = previousEnd
    if (flags and 0x1 != 0) { dataPos = base + buffer.getInt(pos); pos += 4 }
    var firstFlags: Int? = null
    if (flags and 0x4 != 0) { firstFlags = buffer.getInt(pos); pos += 4 }
    if (count == 0) return dataPos

    track.chunkOffsets += dataPos
    track.chunkSamples += count
    for (i in 0 until count) {
        var duration = defaultDuration
        var size = defaultSize
        var sampleFlags = if (i == 0 && firstFlags != null) firstFlags else defaultFlags
        var timeOffset = 0
        if (flags and 0x100 != 0) { duration = buffer.getInt(pos); pos += 4 }
        if (flags and 0x200 != 0) { size = buffer.getInt(pos); pos += 4 }
        if (flags and 0x400 != 0) { sampleFlags = buffer.getInt(pos); pos += 4 }
        if (flags and 0x800 != 0) { timeOffset = buffer.getInt(pos); pos += 4 }
        track.durations += duration
        track.sizes += size
        track.timeOffsets += timeOffset
        // This flag means "cannot be shown without earlier pictures".
        track.sync += sampleFlags and 0x10000 == 0
        track.totalDuration += duration
        dataPos += size
    }
    return dataPos
}

private fun box(type: String, write: DataOutputStream.() -> Unit): ByteArray {
    val content = ByteArrayOutputStream().also { DataOutputStream(it).write() }.toByteArray()
    return ByteBuffer.allocate(content.size + 8)
        .putInt(content.size + 8).put(type.toByteArray(Charsets.ISO_8859_1)).put(content).array()
}

private fun writeHeader(top: Top, tracks: List<Track>, fileSize: Long, shift: Long): ByteArray {
    val out = ByteArrayOutputStream()
    out.write(top.ftyp)
    out.write(writeMoov(top.moov, tracks, shift))
    // The whole original file becomes the data of the new one.
    DataOutputStream(out).apply {
        writeInt(1)
        writeBytes("mdat")
        writeLong(fileSize + 16)
    }
    return out.toByteArray()
}

private fun writeMoov(moov: ByteArray, tracks: List<Track>, shift: Long): ByteArray {
    val mvhd = boxes(moov, 8, moov.size).named("mvhd")
    val long = moov[mvhd.content].toInt() == 1
    val timescale = ByteBuffer.wrap(moov)
        .getInt(mvhd.content + if (long) 20 else 12).toLong() and 0xFFFFFFFFL
    val used = tracks.filter { it.sizes.isNotEmpty() && it.timescale > 0 }
    fun movieTime(track: Track) = track.totalDuration * timescale / track.timescale
    return box("moov") {
        write(withDuration(moov, mvhd, if (long) 24 else 16, long, used.maxOf { movieTime(it) }))
        used.forEach { write(writeTrak(it, movieTime(it), shift)) }
    }
}

// Copies a box and sets its duration, which is 0 in fragmented files. field: position in the content.
private fun withDuration(
    data: ByteArray,
    box: Box,
    field: Int,
    long: Boolean,
    duration: Long,
): ByteArray {
    val copy = data.copyOfRange(box.start, box.end)
    val buffer = ByteBuffer.wrap(copy)
    if (long) buffer.putLong(8 + field, duration) else buffer.putInt(8 + field, duration.toInt())
    return copy
}

private fun writeTrak(track: Track, movieDuration: Long, shift: Long): ByteArray {
    val data = track.trak
    fun DataOutputStream.copy(box: Box) = write(data, box.start, box.end - box.start)
    return box("trak") {
        boxes(data, 8, data.size).forEach { part ->
            when (part.type) {
                "tkhd" -> {
                    val long = data[part.content].toInt() == 1
                    write(withDuration(data, part, if (long) 28 else 20, long, movieDuration))
                }
                "mdia" -> write(box("mdia") {
                    boxes(data, part).forEach { child ->
                        when (child.type) {
                            "mdhd" -> {
                                val long = data[child.content].toInt() == 1
                                val field = if (long) 24 else 16
                                write(withDuration(data, child, field, long, track.totalDuration))
                            }
                            "minf" -> write(box("minf") {
                                boxes(data, child).forEach {
                                    if (it.type == "stbl") write(writeStbl(track, it, shift)) else copy(it)
                                }
                            })
                            else -> copy(child)
                        }
                    }
                })
                // The edit list describes the empty fragmented header, so it no longer applies.
                "edts" -> Unit
                else -> copy(part)
            }
        }
    }
}

private fun writeStbl(track: Track, stbl: Box, shift: Long): ByteArray = box("stbl") {
    val stsd = boxes(track.trak, stbl).named("stsd")
    write(track.trak, stsd.start, stsd.end - stsd.start)
    write(runTable("stts", 0, track.durations))
    // Version 1: offsets may be negative.
    if (track.timeOffsets.any { it != 0 }) write(runTable("ctts", 1, track.timeOffsets))
    if (track.sync.any { !it }) {
        write(box("stss") {
            val numbers = track.sync.indices.filter { track.sync[it] }
            writeInt(0)
            writeInt(numbers.size)
            numbers.forEach { writeInt(it + 1) }
        })
    }
    write(box("stsc") {
        val changes = track.chunkSamples.indices
            .filter { it == 0 || track.chunkSamples[it] != track.chunkSamples[it - 1] }
        writeInt(0)
        writeInt(changes.size)
        changes.forEach {
            writeInt(it + 1)
            writeInt(track.chunkSamples[it])
            writeInt(1)
        }
    })
    write(box("stsz") {
        writeInt(0)
        writeInt(0)
        writeInt(track.sizes.size)
        track.sizes.forEach { writeInt(it) }
    })
    write(box("co64") {
        writeInt(0)
        writeInt(track.chunkOffsets.size)
        track.chunkOffsets.forEach { writeLong(it + shift) }
    })
}

// stts and ctts store equal neighbouring values once, with a count.
private fun runTable(type: String, version: Int, values: List<Int>): ByteArray = box(type) {
    val starts = values.indices.filter { it == 0 || values[it] != values[it - 1] }
    writeInt(version shl 24)
    writeInt(starts.size)
    starts.forEachIndexed { i, start ->
        writeInt((if (i < starts.lastIndex) starts[i + 1] else values.size) - start)
        writeInt(values[start])
    }
}
