package com.darlisonfarich.gadgetlink.noise

/**
 * Quando o link precisa do processador do celular acordado (build 61).
 *
 * O Android põe o processador para dormir assim que nada o segura, e os temporizadores do link (a espera de
 * reconexão do [LinkSupervisor], o ping de 20 s do WebSocket) só contam o tempo acordado. Sem nada segurando, uma
 * queda com a tela apagada só era notada e religada quando outra coisa acordava o aparelho: a queda das 02:21 voltou
 * às 02:34, quando o dono mexeu no celular. Por isso o link segura o processador em todo estado em que está de pé ou
 * voltando: registrado (os pings mantêm a conexão viva e acusam uma conexão morta em até 40 s), conectando,
 * buscando a VM, girando o token e esperando para reconectar. Solta quando não há o que manter: parado, sem
 * pareamento ou com pareamento inutilizável (esses só mudam com o dono no app).
 */
object LinkWake {
    fun needsCpu(state: SupervisorState?): Boolean = when (state) {
        null, SupervisorState.STOPPED, SupervisorState.NOT_PAIRED, SupervisorState.INVALID_PAIRING -> false
        SupervisorState.IDLE, SupervisorState.REFRESHING_TOKEN, SupervisorState.FETCHING_VMS, SupervisorState.NO_VM,
        SupervisorState.CONNECTING, SupervisorState.REGISTERED, SupervisorState.WAITING_TO_RECONNECT -> true
    }
}
