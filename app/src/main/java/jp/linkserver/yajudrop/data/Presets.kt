package jp.linkserver.yajudrop.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.ByteArrayOutputStream
import java.io.InputStream

enum class Preset(val id: String, val title: String) {
    YAJU("yaju", "野獣先輩"),
    IKISUGI("ikisugi", "イキスギィ！"),
    MUR("mur", "MUR"),
    YARIMASU("yarimasu", "やりますねぇ！"),
    KBTIT("kbtit", "KBTIT"),
    NKTIDKSG("nktidksg", "NKTIDKSG"),
    AKIRA("akira", "変態オナニー青年アキラ");

    fun image(context: Context): Bitmap = context.assets.open("presets/$id.jpg").use {
        checkNotNull(BitmapFactory.decodeStream(it))
    }

    fun png(context: Context): InputStream {
        val data = ByteArrayOutputStream()
        check(image(context).compress(Bitmap.CompressFormat.PNG, 100, data))
        return data.toByteArray().inputStream()
    }

    companion object {
        fun find(id: String?) = entries.firstOrNull { it.id == id }
    }
}
