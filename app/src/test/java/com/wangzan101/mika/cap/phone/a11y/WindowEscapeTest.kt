package com.wangzan101.mika.cap.phone.a11y

import com.wangzan101.mika.cap.phone.a11y.WindowEscape.Left
import com.wangzan101.mika.cap.phone.a11y.WindowEscape.PulledBackNew
import com.wangzan101.mika.cap.phone.a11y.WindowEscape.Stayed
import org.junit.Assert.assertEquals
import org.junit.Test

class WindowEscapeTest {
    private val wa = "com.whatsapp"

    private fun decide(
        ourTask: Int = 41, mainBefore: Int = 7, agentTop: String? = null, mainTask: Int = 41, mainTop: String? = wa,
        pulledBackNew: Boolean = false, ownerTapped: Boolean = false,
    ) = WindowEscape.decide(wa, ourTask, mainBefore, agentTop, mainTask, mainTop, pulledBackNew, ownerTapped)

    @Test fun theAgentsTaskMovedToTheOwnersScreenLeft() {
        // 05/12: a tela de entrada do WhatsApp abriu a principal e o sistema levou a tarefa toda para a tela do dono
        assertEquals(Left(41), decide())
    }

    @Test fun aNewTaskOfTheAppOnTopOfTheOwnersScreenRightAfterTheOpeningLeftToo() {
        // a abertura falhou em ver o app (tarefa -1), mas a tela do dono ganhou em cima uma tarefa do app que não estava lá
        assertEquals(Left(52), decide(ourTask = -1, mainTask = 52))
    }

    @Test fun stillInTheAgentsWindowStayed() {
        assertEquals(Stayed, decide(agentTop = wa, mainTask = 7, mainTop = "com.home"))
    }

    @Test fun theOwnerUsingTheSameAppSinceBeforeIsNotAnEscape() {
        // o mesmo app já estava em cima na tela do dono antes do passo, em outra tarefa: é dele
        assertEquals(Stayed, decide(ourTask = 41, mainBefore = 9, mainTask = 9))
    }

    @Test fun theOwnerTouchingTheirScreenDuringTheStepKeepsEverythingTheirs() {
        assertEquals(Stayed, decide(ownerTapped = true))
        assertEquals(Stayed, decide(pulledBackNew = true, agentTop = wa, ownerTapped = true))
    }

    @Test fun anotherAppOnTheOwnersScreenIsNotAnEscape() {
        assertEquals(Stayed, decide(mainTop = "com.other"))
    }

    @Test fun noTaskOnTheOwnersScreenIsNotAnEscape() {
        assertEquals(Stayed, decide(mainTask = -1, mainTop = null))
    }

    @Test fun aNewTaskPulledBackIntoTheUntrustedWindowWillLeaveAgain() {
        assertEquals(PulledBackNew, decide(agentTop = wa, mainTask = 7, mainTop = "com.home", pulledBackNew = true))
    }

    @Test fun aPullBackThatDidNotLandInTheAgentsWindowIsNotCountedAsBack() {
        assertEquals(Stayed, decide(agentTop = "com.other", mainTask = 7, mainTop = "com.home", pulledBackNew = true))
    }
}
