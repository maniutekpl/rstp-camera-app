// Access to the recordings folder on a network share (SMB): address parsing and folder listing.
package pl.domowe.kamery

import android.net.Uri
import android.util.Log
import com.hierynomus.mserref.NtStatus
import com.hierynomus.msfscc.FileAttributes
import com.hierynomus.mssmb2.SMBApiException
import com.hierynomus.protocol.transport.TransportException
import com.hierynomus.security.bc.BCSecurityProvider
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.SmbConfig
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.common.SMBRuntimeException
import com.hierynomus.smbj.share.DiskShare
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

private const val TAG = "SmbShare"

// address: as typed by the user, e.g. "\\server\share\folder".
data class RecordingServer(val address: String, val user: String, val password: String)

// Share address split up; path uses backslashes and is "" for the share root.
data class SmbLocation(val host: String, val share: String, val path: String)

data class SmbEntry(val name: String, val isDir: Boolean, val size: Long)

// Accepts both "\\server\share\folder" (as in Windows) and "smb://server/share/folder".
fun parseSmbAddress(address: String): SmbLocation? {
    val parts = address.trim().removePrefix("smb://").replace('\\', '/')
        .split('/').filter { it.isNotEmpty() }
    if (parts.size < 2) return null
    return SmbLocation(parts[0], parts[1], parts.drop(2).joinToString("\\"))
}

fun childPath(path: String, name: String) = if (path.isEmpty()) name else "$path\\$name"

// VLC address of a file on the share; each path part is URL-encoded.
fun smbUrl(location: SmbLocation, path: String): String =
    Uri.Builder().scheme("smb").encodedAuthority(location.host).appendPath(location.share)
        .apply { path.split('\\').forEach { appendPath(it) } }
        .build().toString()

// Lists a folder (path is relative to the share root). Throws IOException with a message for the user.
suspend fun listSmb(server: RecordingServer, path: String): List<SmbEntry> =
    withContext(Dispatchers.IO) {
        val location = parseSmbAddress(server.address)
            ?: throw IOException("Adres musi mieć postać \\\\serwer\\udział\\folder")
        smbErrors { readFolder(location, path, server.user, server.password) }
    }

// Turns library errors into IOException with a message for the user.
fun <T> smbErrors(block: () -> T): T = try {
    block()
} catch (e: SMBApiException) {
    Log.w(TAG, "SMB error", e)
    throw IOException(smbErrorText(e), e)
} catch (e: SMBRuntimeException) {
    Log.w(TAG, "SMB failure", e)
    throw IOException("Błąd SMB: ${e.message}", e)
} catch (e: TransportException) {
    Log.w(TAG, "Connection failed", e)
    throw IOException("Brak połączenia z serwerem: ${e.message}", e)
} catch (e: SocketException) {
    Log.w(TAG, "Connection failed", e)
    throw IOException("Brak połączenia z serwerem: ${e.message}", e)
} catch (e: SocketTimeoutException) {
    Log.w(TAG, "Connection failed", e)
    throw IOException("Serwer nie odpowiada", e)
} catch (e: UnknownHostException) {
    Log.w(TAG, "Connection failed", e)
    throw IOException("Nie znaleziono serwera: ${e.message}", e)
}

// Android's built-in crypto lacks MD4 (needed for NTLM login), so BouncyCastle is used.
fun newSmbClient() = SMBClient(
    SmbConfig.builder()
        .withSecurityProvider(BCSecurityProvider())
        .withTimeout(15, TimeUnit.SECONDS)
        .build(),
)

// Closing the client closes the share and the connection too.
fun connectShare(client: SMBClient, location: SmbLocation, user: String, password: String): DiskShare =
    client.connect(location.host)
        .authenticate(AuthenticationContext(user, password.toCharArray(), ""))
        .connectShare(location.share) as DiskShare

private fun readFolder(
    location: SmbLocation,
    path: String,
    user: String,
    password: String,
): List<SmbEntry> = newSmbClient().use { client ->
    val (folders, files) = connectShare(client, location, user, password).list(path)
        .filter { it.fileName != "." && it.fileName != ".." }
        .map {
            SmbEntry(
                name = it.fileName,
                isDir = (it.fileAttributes and FileAttributes.FILE_ATTRIBUTE_DIRECTORY.value) != 0L,
                size = it.endOfFile,
            )
        }
        .partition { it.isDir }
    // Folders A→Z first, then files newest first (names start with the date).
    folders.sortedBy { it.name } + files.sortedByDescending { it.name }
}

private fun smbErrorText(e: SMBApiException): String = when (e.status) {
    NtStatus.STATUS_LOGON_FAILURE -> "Zły login lub hasło"
    NtStatus.STATUS_ACCESS_DENIED -> "Brak dostępu do tego folderu"
    NtStatus.STATUS_BAD_NETWORK_NAME -> "Nie ma takiego udziału na serwerze"
    NtStatus.STATUS_OBJECT_NAME_NOT_FOUND,
    NtStatus.STATUS_OBJECT_PATH_NOT_FOUND -> "Nie ma takiego folderu"
    else -> "Błąd serwera: ${e.status}"
}
