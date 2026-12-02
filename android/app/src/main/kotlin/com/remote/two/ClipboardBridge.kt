package com.remote.two

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context

/** Clipboard access is restricted to explicit user/session actions; Android may limit background reads. */
object ClipboardBridge {
    fun read(context: Context): String? {
        val manager = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        if (!manager.hasPrimaryClip()) return null
        return manager.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString()
    }
    fun write(context: Context, value: String) {
        val manager = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        manager.setPrimaryClip(ClipData.newPlainText("Remote Two", value))
    }
}
