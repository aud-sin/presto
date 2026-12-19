package io.github.aud_sin.presto.tv

import android.content.res.AssetManager
import io.github.aud_sin.presto.tv.cdn.NativePopResolver
import io.github.aud_sin.presto.tv.cdn.PopMappings

internal object AndroidNativePop {
    /** Open on a worker thread and reuse the resulting offline resolver. */
    fun open(assets: AssetManager): NativePopResolver = NativePopResolver(PopMappings.load { path ->
        assets.open(path).bufferedReader().use { it.readText() }
    })
}
