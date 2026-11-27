package com.eink.screensaver

/** Main-thread ownership of a tagged wake and its pending callbacks. */
internal class VendorWakeCycle {
    private var owner: Any? = null

    fun begin(): Any = Any().also { owner = it }

    fun owns(token: Any): Boolean = owner === token

    fun finish(): Boolean {
        val pending = owner != null
        owner = null
        return pending
    }
}
