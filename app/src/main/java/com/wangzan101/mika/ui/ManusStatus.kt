package com.wangzan101.mika.ui

import java.text.Normalizer

/**
 * Novo design do Manus (build 72): a verdade do status em um lugar só.
 *
 * Regra dura: PRONTO só com todas as pernas de pé e verificação feita.
 * Qualquer perna caída vira a causa nomeada; sem verificação, NÃO VERIFICADO.
 * Início, diagnóstico e busca leem daqui — nunca calculam por conta própria.
 */
enum class ManusTab(val label: String) {
    Inicio("Início"),
    Conectar("Conectar"),
    Permissoes("Permissões"),
    Diagnostico("Diagnóstico"),
}

enum class ManusLeg(val label: String, val tab: ManusTab) {
    Pareamento("Pareamento", ManusTab.Conectar),
    Conexao("Conexão com o Muse", ManusTab.Conectar),
    Controle("Controle do celular", ManusTab.Conectar),
    Ajudante("Ajudante", ManusTab.Permissoes),
    Acessibilidade("Acessibilidade", ManusTab.Permissoes),
    Notificacoes("Notificações", ManusTab.Permissoes),
    Bateria("Bateria sem restrição", ManusTab.Permissoes),
}

enum class LegState { Ok, Falhou, NaoTestado }

data class ManusLegStatus(
    val leg: ManusLeg,
    val state: LegState,
    /** Uma linha curta, em pt-BR simples. */
    val detail: String,
    /** Só bateria pode degradar sem bloquear (protótipo aprovado). */
    val degradante: Boolean = false,
)

data class ManusSnapshot(
    val legs: List<ManusLegStatus>,
    /** false até a primeira leitura real terminar. */
    val verificado: Boolean,
    /** Hora da última verificação real, já formatada; null se nunca. */
    val verificadoAs: String? = null,
    val tarefaRodando: Boolean = false,
)

data class ManusVerdict(
    /** PRONTO, DEGRADADO, NÃO VERIFICADO ou a causa nomeada. */
    val titulo: String,
    /** Uma linha: o porquê. */
    val motivo: String,
    /** O único próximo passo; null quando está tudo pronto. */
    val proximoPasso: String?,
    val proximaAba: ManusTab,
    val problemas: Int,
    val pronto: Boolean,
)

object ManusStatus {
    fun verdict(s: ManusSnapshot): ManusVerdict {
        val complete = s.legs.map { it.leg }.toSet() == ManusLeg.entries.toSet() &&
            s.legs.size == ManusLeg.entries.size
        if (!s.verificado || !complete) {
            return ManusVerdict(
                titulo = "NÃO VERIFICADO",
                motivo = "Ainda não conferi de verdade.",
                proximoPasso = "Verificar agora",
                proximaAba = ManusTab.Inicio,
                problemas = 0,
                pronto = false,
            )
        }
        val falhas = s.legs.filter { it.state == LegState.Falhou }
        val bloqueantes = falhas.filter { !(it.degradante && it.leg == ManusLeg.Bateria) }
        val naoTestadas = s.legs.filter { it.state == LegState.NaoTestado }
        val quando = s.verificadoAs?.let { " Conferido às $it." } ?: ""
        return when {
            bloqueantes.isNotEmpty() -> {
                val primeira = bloqueantes.first()
                ManusVerdict(
                    titulo = tituloDaCausa(primeira.leg),
                    motivo = primeira.detail + quando,
                    proximoPasso = passoDaCausa(primeira.leg),
                    proximaAba = primeira.leg.tab,
                    problemas = falhas.size + naoTestadas.size,
                    pronto = false,
                )
            }
            naoTestadas.isNotEmpty() -> ManusVerdict(
                titulo = "NÃO VERIFICADO",
                motivo = "Falta conferir: ${naoTestadas.first().leg.label.lowercase()}.$quando",
                proximoPasso = "Verificar agora",
                proximaAba = ManusTab.Diagnostico,
                problemas = falhas.size + naoTestadas.size,
                pronto = false,
            )
            falhas.isNotEmpty() -> ManusVerdict(
                titulo = "DEGRADADO",
                motivo = falhas.first().detail + quando,
                proximoPasso = passoDaCausa(falhas.first().leg),
                proximaAba = falhas.first().leg.tab,
                problemas = falhas.size,
                pronto = false,
            )
            s.tarefaRodando -> ManusVerdict(
                titulo = "TRABALHANDO",
                motivo = "Tarefa rodando agora.$quando",
                proximoPasso = null,
                proximaAba = ManusTab.Inicio,
                problemas = 0,
                pronto = false,
            )
            else -> ManusVerdict(
                titulo = "PRONTO",
                motivo = "Tudo de pé.$quando",
                proximoPasso = null,
                proximaAba = ManusTab.Inicio,
                problemas = 0,
                pronto = true,
            )
        }
    }

    private fun tituloDaCausa(leg: ManusLeg): String = when (leg) {
        ManusLeg.Pareamento -> "SEM PAREAMENTO"
        ManusLeg.Conexao -> "SEM CONEXÃO"
        ManusLeg.Controle -> "CONTROLE DESLIGADO"
        ManusLeg.Ajudante -> "AJUDANTE PARADO"
        ManusLeg.Acessibilidade -> "FALTA ACESSIBILIDADE"
        ManusLeg.Notificacoes -> "SEM NOTIFICAÇÕES"
        ManusLeg.Bateria -> "DEGRADADO"
    }

    private fun passoDaCausa(leg: ManusLeg): String = when (leg) {
        ManusLeg.Pareamento -> "Parear agora"
        ManusLeg.Conexao -> "Conectar agora"
        ManusLeg.Controle -> "Ligar o controle"
        ManusLeg.Ajudante -> "Ligar o ajudante"
        ManusLeg.Acessibilidade -> "Permitir acessibilidade"
        ManusLeg.Notificacoes -> "Permitir notificações"
        ManusLeg.Bateria -> "Liberar a bateria"
    }

    /** Passos da instalação guiada, na ordem; o atual é o primeiro não concluído. */
    fun installSteps(s: ManusSnapshot): List<Pair<String, Boolean>> {
        fun ok(leg: ManusLeg) = s.legs.firstOrNull { it.leg == leg }?.state == LegState.Ok
        return listOf(
            "Parear com o Muse" to ok(ManusLeg.Pareamento),
            "Conectar" to ok(ManusLeg.Conexao),
            "Ligar o controle do celular" to ok(ManusLeg.Controle),
            "Ligar o ajudante" to ok(ManusLeg.Ajudante),
            "Permitir acessibilidade e notificações" to (ok(ManusLeg.Acessibilidade) && ok(ManusLeg.Notificacoes)),
        )
    }
}

/** Uma função achável pela busca: nome simples + sinônimos do Darlison. */
data class ManusFunction(
    val nome: String,
    val detalhe: String,
    val tab: ManusTab,
    val sinonimos: List<String> = emptyList(),
)

object ManusSearch {
    val functions: List<ManusFunction> = listOf(
        ManusFunction("Parear", "Ligar este celular ao Muse", ManusTab.Conectar, listOf("pareamento", "bluetooth", "codigo")),
        ManusFunction("Conectar", "Entrar no Muse agora", ManusTab.Conectar, listOf("conexao", "ligar", "online")),
        ManusFunction("Controle do celular", "O agente ver e usar o celular", ManusTab.Conectar, listOf("controle", "telefone", "zap", "whatsapp")),
        ManusFunction("Acessibilidade", "Permissão para tocar na tela", ManusTab.Permissoes, listOf("acessibilidade", "permissao", "tocar")),
        ManusFunction("Notificações", "Avisos do Manus", ManusTab.Permissoes, listOf("notificacao", "aviso", "alerta")),
        ManusFunction("Bateria", "Não deixar o sistema matar o Manus", ManusTab.Permissoes, listOf("bateria", "segundo plano", "autostart")),
        ManusFunction("Ajudante", "Controle interno do app", ManusTab.Permissoes, listOf("ajudante", "helper", "instalar", "configurar")),
        ManusFunction("Diagnóstico", "O que está de pé e o que caiu", ManusTab.Diagnostico, listOf("diagnostico", "erro", "problema", "registro", "log")),
        ManusFunction("Modo Banco", "Pausar acessibilidade, overlay e helper", ManusTab.Inicio, listOf("banco", "nubank", "pausar", "seguranca")),
        ManusFunction("Parar", "Parar a tarefa e o link", ManusTab.Inicio, listOf("parar", "cancelar", "pausar", "stop")),
    )

    fun normalize(text: String): String =
        Normalizer.normalize(text.lowercase(), Normalizer.Form.NFD)
            .replace(Regex("\\p{Mn}+"), "")
            .trim()

    fun search(query: String): List<ManusFunction> {
        val q = normalize(query)
        if (q.isEmpty()) return emptyList()
        val terms = q.split(Regex("\\s+")).filter { it.isNotEmpty() }
        return functions.filter { f ->
            val hay = normalize(f.nome + " " + f.detalhe + " " + f.sinonimos.joinToString(" "))
            terms.all { hay.contains(it) }
        }
    }
}
