package online.qubiteapp.app.copy

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.ContactsContract
import androidx.core.content.ContextCompat
import java.io.File

/** Контакты телефона одним файлом vCard: его понимает любой телефон и почта. */
object Contacts {
    const val NAME = "Контакты.vcf"
    fun allowed(context: Context) = ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED

    /** false — контактов нет. */
    fun write(context: Context, to: File): Boolean {
        val people = context.contentResolver.query(ContactsContract.Contacts.CONTENT_URI, arrayOf(ContactsContract.Contacts.LOOKUP_KEY), null, null, ContactsContract.Contacts._ID)
            ?.use { buildList { while (it.moveToNext()) add(it.getString(0)) } }.orEmpty()
        to.parentFile?.mkdirs()
        // Все сразу в один адрес не помещаются.
        to.outputStream().use { out ->
            for (some in people.chunked(50)) context.contentResolver.openAssetFileDescriptor(Uri.withAppendedPath(ContactsContract.Contacts.CONTENT_MULTI_VCARD_URI, Uri.encode(some.joinToString(":"))), "r")
                ?.use { it.createInputStream().use { input -> input.copyTo(out) } }
        }
        return people.isNotEmpty()
    }
}
