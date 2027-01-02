package jp.linkserver.yajudrop.data

import androidx.annotation.StringRes
import jp.linkserver.yajudrop.R
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.ByteArrayOutputStream
import java.io.InputStream

enum class Preset(val id: String, @get:StringRes val titleRes: Int, width: Int, height: Int) {
    YAJU("yaju", R.string.preset_yaju, 600, 456),
    YARIMASU("yarimasu", R.string.preset_yarimasu, 360, 270),
    IKISUGI("ikisugi", R.string.preset_ikisugi, 200, 150),
    MUR("mur", R.string.preset_mur, 190, 175),
    KMR("kmr", R.string.preset_kmr, 640, 480),
    KBTIT("kbtit", R.string.preset_kbtit, 481, 363),
    NKTIDKSG("nktidksg", R.string.preset_nktidksg, 484, 460),
    AKIRA("akira", R.string.preset_akira, 720, 528);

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
