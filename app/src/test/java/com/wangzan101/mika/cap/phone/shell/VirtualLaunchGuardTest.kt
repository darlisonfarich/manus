package com.wangzan101.mika.cap.phone.shell

import org.junit.Assert.assertEquals
import org.junit.Test

class VirtualLaunchGuardTest {
    private val main = 0
    private val virtual = 59
    private fun row(display: Int, visible: Boolean = false, id: Int = -1, user: Int = 0) = VirtualLaunchGuard.Row(display, visible, id, user)

    @Test fun noExistingTaskProceeds() {
        assertEquals(VirtualLaunchGuard.PreLaunch.PROCEED, VirtualLaunchGuard.preLaunch(emptyList(), main))
        assertEquals(VirtualLaunchGuard.PreLaunch.PROCEED, VirtualLaunchGuard.preLaunch(listOf(row(virtual, true)), main))
    }

    @Test fun backgroundTaskOnMainIsPulledBackNotRefused() {
        // Task só atrás na principal: puxar de volta pra virtual (Manus 96 / resumeKept).
        assertEquals(VirtualLaunchGuard.PreLaunch.MOVE_FROM_MAIN, VirtualLaunchGuard.preLaunch(listOf(row(main)), main))
        assertEquals(
            VirtualLaunchGuard.PreLaunch.MOVE_FROM_MAIN,
            VirtualLaunchGuard.preLaunch(listOf(row(virtual), row(main)), main),
        )
    }

    @Test fun visibleOnMainIsInUse() {
        assertEquals(VirtualLaunchGuard.PreLaunch.IN_USE_ON_MAIN, VirtualLaunchGuard.preLaunch(listOf(row(main, true)), main))
    }

    @Test fun postLaunchOkOnlyOnVirtual() {
        assertEquals(VirtualLaunchGuard.PostLaunch.OK, VirtualLaunchGuard.postLaunch(listOf(row(virtual, true, 1)), main, virtual))
        assertEquals(VirtualLaunchGuard.PostLaunch.NO_TASK_YET, VirtualLaunchGuard.postLaunch(emptyList(), main, virtual))
        // Task velha atrás na virtual não aprova sucesso.
        assertEquals(VirtualLaunchGuard.PostLaunch.NO_TASK_YET, VirtualLaunchGuard.postLaunch(listOf(row(virtual)), main, virtual))
    }

    @Test fun postLaunchVisibleOnMainIsLeak() {
        assertEquals(
            VirtualLaunchGuard.PostLaunch.LEAKED_TO_MAIN,
            VirtualLaunchGuard.postLaunch(listOf(row(main, true)), main, virtual),
        )
        assertEquals(
            VirtualLaunchGuard.PostLaunch.LEAKED_TO_MAIN,
            VirtualLaunchGuard.postLaunch(listOf(row(virtual), row(main, true)), main, virtual),
        )
        // Visível na virtual mas outra task atrás na principal: ainda vazamento.
        assertEquals(
            VirtualLaunchGuard.PostLaunch.LEAKED_TO_MAIN,
            VirtualLaunchGuard.postLaunch(listOf(row(virtual, true, 1), row(main)), main, virtual),
        )
        // Só restou atrás na principal: também não é sucesso virtual.
        assertEquals(
            VirtualLaunchGuard.PostLaunch.LEAKED_TO_MAIN,
            VirtualLaunchGuard.postLaunch(listOf(row(main)), main, virtual),
        )
    }

    @Test fun postLaunchIdentityOldTaskDoesNotApprove() {
        // Task velha (id 7, ja existia atras) visivel na virtual nao prova lancamento.
        assertEquals(VirtualLaunchGuard.PostLaunch.NO_TASK_YET,
            VirtualLaunchGuard.postLaunch(listOf(row(virtual, true, 7)), main, virtual, setOf(7), emptySet()))
        // Task nova (id 8) aprova; reuso da ja visivel na virtual aprova declarado.
        assertEquals(VirtualLaunchGuard.PostLaunch.OK,
            VirtualLaunchGuard.postLaunch(listOf(row(virtual, true, 8)), main, virtual, setOf(7), emptySet()))
        assertEquals(VirtualLaunchGuard.PostLaunch.OK,
            VirtualLaunchGuard.postLaunch(listOf(row(virtual, true, 7)), main, virtual, setOf(7), setOf(7)))
        // Clone 999 na principal = vazamento/recusa igual.
        assertEquals(VirtualLaunchGuard.PreLaunch.MOVE_FROM_MAIN,
            VirtualLaunchGuard.preLaunch(listOf(row(main, false, 9, 999)), main))
    }

    @Test fun postLaunchUnreadableIdentityNeverApproves() {
        assertEquals(VirtualLaunchGuard.PostLaunch.NO_TASK_YET,
            VirtualLaunchGuard.postLaunch(listOf(row(virtual, true, -1)), main, virtual))
        assertEquals(VirtualLaunchGuard.PostLaunch.NO_TASK_YET,
            VirtualLaunchGuard.postLaunch(listOf(row(virtual, true, 0)), main, virtual, emptySet(), setOf(0)))
    }

    @Test fun recentsNewCardIsLeakPreExistingIsNot() {
        val pkg = "com.miui.calculator"
        fun rec(id: Int, user: Int = 0, p: String = pkg) = VirtualLaunchGuard.RecentRow(id, user, p)
        // Caso Dev2 103: nenhum cartao antes, cartao novo depois = vazamento.
        assertEquals(true, VirtualLaunchGuard.recentsLeaked(emptyList(), listOf(rec(42)), pkg, 0))
        // Cartao pre-existente identico nao e novo; outro pacote/user nao conta.
        assertEquals(false, VirtualLaunchGuard.recentsLeaked(listOf(rec(42)), listOf(rec(42)), pkg, 0))
        assertEquals(false, VirtualLaunchGuard.recentsLeaked(emptyList(), listOf(rec(42, 999), rec(43, 0, "other.pkg")), pkg, 0))
        // Identidade ilegivel do alvo nunca aprova.
        assertEquals(true, VirtualLaunchGuard.recentsLeaked(emptyList(), listOf(rec(-1)), pkg, 0))
        // Cartao que some no fim mas existiu no meio: snapshot do meio acusa.
        assertEquals(true, VirtualLaunchGuard.recentsLeaked(emptyList(), listOf(rec(42)), pkg, 0))
    }

    @Test fun handlerRequiresNewVisibleTaskOnVirtual() {
        // Sem pouso (system silencioso) nao aprova; handler velho visivel nao aprova.
        assertEquals(VirtualLaunchGuard.PostLaunch.NO_TASK_YET,
            VirtualLaunchGuard.handlerPostLaunch(emptyList(), main, virtual, setOf(7), setOf(7)))
        assertEquals(VirtualLaunchGuard.PostLaunch.NO_TASK_YET,
            VirtualLaunchGuard.handlerPostLaunch(listOf(row(virtual, true, 7)), main, virtual, setOf(7), setOf(7)))
        // Task nova visivel na virtual aprova; handler na principal vaza.
        assertEquals(VirtualLaunchGuard.PostLaunch.OK,
            VirtualLaunchGuard.handlerPostLaunch(listOf(row(virtual, true, 8)), main, virtual, setOf(7), setOf(7, 8)))
        assertEquals(VirtualLaunchGuard.PostLaunch.LEAKED_TO_MAIN,
            VirtualLaunchGuard.handlerPostLaunch(listOf(row(main, false, 8, 999)), main, virtual, setOf(7), setOf(7, 8)))
        // Task nova visivel na virtual que NAO e o handler nao aprova.
        assertEquals(VirtualLaunchGuard.PostLaunch.NO_TASK_YET,
            VirtualLaunchGuard.handlerPostLaunch(emptyList(), main, virtual, setOf(7), setOf(7, 8)))
        assertEquals(VirtualLaunchGuard.PostLaunch.NO_TASK_YET,
            VirtualLaunchGuard.handlerPostLaunch(listOf(row(virtual, true, 9)), main, virtual, setOf(7), setOf(7, 8)))
    }
}
