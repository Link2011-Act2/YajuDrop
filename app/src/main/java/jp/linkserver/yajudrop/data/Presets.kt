package jp.linkserver.yajudrop.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.ByteArrayOutputStream
import java.io.InputStream

enum class Preset(val id: String, val title: String, width: Int, height: Int) {
    YAJU("yaju", "野獣先輩", 600, 456),
    IKISUGI("ikisugi", "イキスギィ！", 200, 150),
    MUR("mur", "MUR", 190, 175),
    YARIMASU("yarimasu", "やりますねぇ！", 360, 270),
    KBTIT("kbtit", "KBTIT", 481, 363),
    NKTIDKSG("nktidksg", "NKTIDKSG", 484, 460),
    AKIRA("akira", "変態オナニー青年アキラ", 720, 528);

    // Reserve the final size before the preview is decoded, including during file staging.
    val aspectRatio = width.toFloat() / height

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
