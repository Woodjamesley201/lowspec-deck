package dev.lowspecdeck

import android.app.Application
import dev.lowspecdeck.runtime.RuntimeController

class LowSpecApp : Application() {
    val runtime: RuntimeController by lazy { RuntimeController(this) }
    val stack: dev.lowspecdeck.stack.StackController by lazy { dev.lowspecdeck.stack.StackController(runtime) }

    @Deprecated("Deprecated in API 34; still the only Application-level callback with these levels on API 29-33")
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        runtime.onTrimMemory(level)
    }
}
