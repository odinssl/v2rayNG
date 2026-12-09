package go

import android.content.Context

/**
 * Compatibility stub for gomobile go.Seq when libv2ray.aar is not bundled.
 */
object Seq {
    @JvmStatic
    fun setContext(ctx: Context?) {
        // No-op stub
    }
}
