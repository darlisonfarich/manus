package com.wangzan101.mika.cap.phone.shell

import org.junit.Assert.assertEquals
import org.junit.Test

class VirtualLaunchGuardTest {
    private val main = 0
    private val virtual = 59
    private fun row(display: Int, visible: Boolean = false) = VirtualLaunchGuard.Row(display, visible)

    @Test fun noExistingTaskProceeds() {
        assertEquals(VirtualLaunchGuard.PreLaunch.PROCEED, VirtualLaunchGuard.preLaunch(emptyList(), main))
        assertEquals(VirtualLaunchGuard.PreLaunch.PROCEED, VirtualLaunchGuard.preLaunch(listOf(row(virtual, true)), main))
    }

    @Test fun backgroundTaskOnMainMustMoveBeforeLaunch() {
        // Caso Dev99: Calculadora atrás na principal ressurgiu nela ao lançar virtual.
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
        assertEquals(VirtualLaunchGuard.PostLaunch.OK, VirtualLaunchGuard.postLaunch(listOf(row(virtual, true)), main, virtual))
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
            VirtualLaunchGuard.postLaunch(listOf(row(virtual, true), row(main)), main, virtual),
        )
        // Só restou atrás na principal: também não é sucesso virtual.
        assertEquals(
            VirtualLaunchGuard.PostLaunch.LEAKED_TO_MAIN,
            VirtualLaunchGuard.postLaunch(listOf(row(main)), main, virtual),
        )
    }
}
