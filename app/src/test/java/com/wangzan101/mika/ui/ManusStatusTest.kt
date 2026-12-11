package com.wangzan101.mika.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ManusStatusTest {
    private fun leg(leg: ManusLeg, state: LegState, degradante: Boolean = false) =
        ManusLegStatus(leg, state, "detalhe ${leg.name}", degradante)

    private fun allOk() = ManusLeg.entries.map { leg(it, LegState.Ok) }

    @Test fun prontoSoComTudoDePeEVerificado() {
        val v = ManusStatus.verdict(ManusSnapshot(allOk(), verificado = true, verificadoAs = "19:42"))
        assertEquals("PRONTO", v.titulo)
        assertTrue(v.pronto)
        assertNull(v.proximoPasso)
        assertTrue(v.motivo.contains("19:42"))
    }

    @Test fun semVerificarNuncaPronto() {
        val v = ManusStatus.verdict(ManusSnapshot(allOk(), verificado = false))
        assertEquals("NÃO VERIFICADO", v.titulo)
        assertFalse(v.pronto)
    }

    @Test fun pernaCaidaViraCausaNomeada() {
        val legs = allOk().map {
            if (it.leg == ManusLeg.Pareamento) leg(it.leg, LegState.Falhou) else it
        }
        val v = ManusStatus.verdict(ManusSnapshot(legs, verificado = true))
        assertEquals("SEM PAREAMENTO", v.titulo)
        assertEquals(ManusTab.Conectar, v.proximaAba)
        assertFalse(v.pronto)
    }

    @Test fun ajudanteParadoNomeado() {
        val legs = allOk().map {
            if (it.leg == ManusLeg.Ajudante) leg(it.leg, LegState.Falhou) else it
        }
        assertEquals("AJUDANTE PARADO", ManusStatus.verdict(ManusSnapshot(legs, true)).titulo)
    }

    @Test fun soBateriaDegradaSemBloquear() {
        val legs = allOk().map {
            if (it.leg == ManusLeg.Bateria) leg(it.leg, LegState.Falhou, degradante = true) else it
        }
        val v = ManusStatus.verdict(ManusSnapshot(legs, verificado = true))
        assertEquals("DEGRADADO", v.titulo)
        assertFalse(v.pronto)
    }

    @Test fun naoTestadoNaoViraPronto() {
        val legs = allOk().map {
            if (it.leg == ManusLeg.Conexao) leg(it.leg, LegState.NaoTestado) else it
        }
        val v = ManusStatus.verdict(ManusSnapshot(legs, verificado = true))
        assertEquals("NÃO VERIFICADO", v.titulo)
        assertFalse(v.pronto)
    }

    @Test fun primeiraFalhaBloqueanteManda() {
        val legs = allOk().map {
            when (it.leg) {
                ManusLeg.Conexao, ManusLeg.Ajudante -> leg(it.leg, LegState.Falhou)
                else -> it
            }
        }
        val v = ManusStatus.verdict(ManusSnapshot(legs, verificado = true))
        assertEquals("SEM CONEXÃO", v.titulo)
        assertEquals(2, v.problemas)
    }

    @Test fun buscaIgnoraAcentoEAchaSinonimo() {
        assertTrue(ManusSearch.search("").isEmpty())
        assertTrue(ManusSearch.search("zap").any { it.nome.contains("Controle") })
        assertTrue(ManusSearch.search("controle celular").any { it.nome.contains("Controle") })
        assertTrue(ManusSearch.search("diagnóstico").any { it.nome == "Diagnóstico" })
        assertTrue(ManusSearch.search("xyzzy").isEmpty())
    }

    @Test fun snapshotIncompletoNuncaPronto() {
        assertEquals("NÃO VERIFICADO", ManusStatus.verdict(ManusSnapshot(emptyList(), true)).titulo)
        assertEquals("NÃO VERIFICADO", ManusStatus.verdict(ManusSnapshot(allOk().drop(1), true)).titulo)
    }

    @Test fun degradanteSoBateria() {
        val legs = allOk().map {
            if (it.leg == ManusLeg.Ajudante) leg(it.leg, LegState.Falhou, degradante = true) else it
        }
        assertEquals("AJUDANTE PARADO", ManusStatus.verdict(ManusSnapshot(legs, true)).titulo)
    }

    @Test fun tarefaRodandoNaoEhPronto() {
        val v = ManusStatus.verdict(ManusSnapshot(allOk(), true, tarefaRodando = true))
        assertEquals("TRABALHANDO", v.titulo)
        assertFalse(v.pronto)
    }

    @Test fun instalacaoGuiadaMarcaConcluidos() {
        val steps = ManusStatus.installSteps(ManusSnapshot(allOk(), verificado = true))
        assertEquals(5, steps.size)
        assertTrue(steps.all { it.second })
    }
}
