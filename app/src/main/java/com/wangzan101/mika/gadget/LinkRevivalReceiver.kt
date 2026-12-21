package com.wangzan101.mika.gadget

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Build 88 (4) opção C: revival invisível primeiro. Receiver exportado mas protegido por
 * INTERACT_ACROSS_USERS_FULL (shell/helper tem, app comum não — mesma trava do
 * HelperHandoffProvider). O helper manda com FLAG_INCLUDE_STOPPED_PACKAGES: acorda o
 * processo sem flash de tela. Só age se o link segue ligado pelo dono (disconnect vence).
 */
class LinkRevivalReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val app = context.applicationContext
        LinkExitDiagnostics.collect(app, "revival")
        if (!GadgetLink.linkEnabled(app)) {
            GadgetBackgroundLog.record(app, "revival_ignored", "link_off", critical = true); return
        }
        GadgetBackgroundLog.record(app, "revival_broadcast", "invisible", critical = true)
        GadgetLink.resumeLinkAfterBoot(app, "revival")
    }
    companion object { const val ACTION = "com.wangzan101.mika.gadget.REVIVE_LINK" }
}
