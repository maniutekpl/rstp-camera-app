// Opens a recording from the network share as a file VLC can read like a local one.
// The recording itself stays untouched; only a quick-start header is put in front of it.
package pl.domowe.kamery

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.ProxyFileDescriptorCallback
import android.os.storage.StorageManager
import android.system.ErrnoException
import android.system.OsConstants
import android.util.Log
import androidx.annotation.RequiresApi
import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.msfscc.fileinformation.FileStandardInformation
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.common.SMBRuntimeException
import com.hierynomus.smbj.share.File
import java.io.IOException
import java.util.EnumSet
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

private const val TAG = "RecordingFile"

// Requests sent to the server at once while collecting the index and reading ahead.
private const val PARALLEL_READS = 16
private const val CHUNK_BYTES = 512 * 1024
private const val CHUNKS_AHEAD = 6
private const val CHUNKS_KEPT = 16

// open() blocks on the network, so it must not run on the main thread; the rest may.
@RequiresApi(Build.VERSION_CODES.O)
class RecordingFile(private val server: RecordingServer, private val path: String) {
    private val pool = Executors.newFixedThreadPool(PARALLEL_READS)
    private var client: SMBClient? = null
    private var descriptor: ParcelFileDescriptor? = null

    @Volatile
    private var cancelled = false

    // Size of the recording when it was opened; a recording in progress grows later.
    @Volatile
    var size = 0L
        private set

    // Throws IOException with a message for the user.
    fun open(context: Context): ParcelFileDescriptor {
        var opened: ParcelFileDescriptor? = null
        try {
            opened = smbErrors { openDescriptor(context) }
        } finally {
            if (opened == null) disconnect()
        }
        synchronized(this) {
            if (!cancelled) {
                descriptor = opened
                return opened
            }
        }
        opened.close()
        throw IOException("Anulowano")
    }

    // Makes pending reads fail quickly, so stopping the player never waits for a lost connection.
    fun cancel() {
        synchronized(this) { cancelled = true }
    }

    // Call after the player has stopped; the connection closes in the background.
    fun close() {
        cancel()
        synchronized(this) { descriptor }?.close()
    }

    private fun openDescriptor(context: Context): ParcelFileDescriptor {
        val location = parseSmbAddress(server.address)
            ?: throw IOException("Zły adres serwera nagrań")
        val smb = newSmbClient().also { client = it }
        val file = connectShare(smb, location, server.user, server.password).openFile(
            path,
            EnumSet.of(AccessMask.GENERIC_READ),
            null,
            SMB2ShareAccess.ALL,
            SMB2CreateDisposition.FILE_OPEN,
            null,
        )
        val reader = SmbReader(file)
        size = reader.size
        val header = buildMp4Header(reader, pool) ?: ByteArray(0)
        val thread = HandlerThread("recording-reader").apply { start() }
        val storage = context.getSystemService(StorageManager::class.java)
        return storage.openProxyFileDescriptor(
            ParcelFileDescriptor.MODE_READ_ONLY,
            Callback(header, reader, thread),
            Handler(thread.looper),
        )
    }

    private fun disconnect() {
        pool.shutdownNow()
        try {
            client?.close()
        } catch (e: IOException) {
            Log.w(TAG, "Closing the connection failed", e)
        } catch (e: SMBRuntimeException) {
            Log.w(TAG, "Closing the connection failed", e)
        }
    }

    // All methods run on one background thread.
    private inner class Callback(
        private val header: ByteArray,
        private val reader: RandomReader,
        private val thread: HandlerThread,
    ) : ProxyFileDescriptorCallback() {
        // Recently used and read-ahead parts of the recording, oldest use first.
        private val chunks = LinkedHashMap<Long, Future<ByteArray>>(CHUNKS_KEPT, 0.75f, true)

        override fun onGetSize() = header.size + reader.size

        override fun onRead(offset: Long, size: Int, data: ByteArray): Int {
            var done = 0
            while (done < size) {
                val pos = offset + done
                val copied = if (pos < header.size) {
                    copy(header, pos.toInt(), data, done, size)
                } else {
                    val filePos = pos - header.size
                    val index = filePos / CHUNK_BYTES
                    copy(chunk(index), (filePos - index * CHUNK_BYTES).toInt(), data, done, size)
                }
                if (copied == 0) break
                done += copied
            }
            return done
        }

        override fun onRelease() {
            disconnect()
            thread.quitSafely()
        }

        private fun copy(from: ByteArray, pos: Int, to: ByteArray, done: Int, size: Int): Int {
            val length = minOf(from.size - pos, size - done).coerceAtLeast(0)
            System.arraycopy(from, pos, to, done, length)
            return length
        }

        private fun chunk(index: Long): ByteArray {
            if (index * CHUNK_BYTES >= reader.size) return ByteArray(0)
            val wanted = request(index)
            for (ahead in index + 1..index + CHUNKS_AHEAD) {
                if (ahead * CHUNK_BYTES < reader.size) request(ahead)
            }
            while (chunks.size > CHUNKS_KEPT) chunks.remove(chunks.keys.first())?.cancel(true)
            while (!cancelled) {
                try {
                    return wanted.get(200, TimeUnit.MILLISECONDS)
                } catch (e: TimeoutException) {
                    continue // still downloading; check again whether the player was closed
                } catch (e: ExecutionException) {
                    Log.w(TAG, "Reading failed", e)
                    chunks.clear() // so that the next read tries again
                    break
                }
            }
            throw ErrnoException("read", OsConstants.EIO)
        }

        private fun request(index: Long) = chunks.getOrPut(index) {
            pool.submit(Callable { reader.read(index * CHUNK_BYTES, CHUNK_BYTES) })
        }
    }
}

private class SmbReader(private val file: File) : RandomReader {
    // Fixed at opening, also for a recording that is still growing.
    override val size: Long =
        file.getFileInformation(FileStandardInformation::class.java).endOfFile

    override fun read(offset: Long, length: Int): ByteArray {
        val data = ByteArray(minOf(length.toLong(), size - offset).coerceAtLeast(0).toInt())
        var done = 0
        try {
            while (done < data.size) {
                val count = file.read(data, offset + done, done, data.size - done)
                if (count <= 0) throw IOException("Nagranie skończyło się za wcześnie")
                done += count
            }
        } catch (e: SMBRuntimeException) {
            throw IOException("Błąd odczytu nagrania: ${e.message}", e)
        }
        return data
    }
}
