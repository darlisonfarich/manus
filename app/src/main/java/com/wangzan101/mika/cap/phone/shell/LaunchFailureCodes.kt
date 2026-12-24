package com.wangzan101.mika.cap.phone.shell

/** Códigos de falha de lançamento virtual: vazamento e estado desconhecido nunca são retryáveis. */
internal object LaunchFailureCodes {
    fun of(code: Int, unresolved: String? = null): String = when (code) {
        ShellService.START_IN_USE_ON_MAIN -> "app_in_use_by_user"
        ShellService.START_TARGET_ON_MAIN -> "target_on_main_do_not_retry"
        ShellService.START_LEAKED_TO_MAIN -> "leaked_to_main_do_not_retry"
        ShellService.START_LAUNCH_UNKNOWN -> "launch_unknown_do_not_retry"
        ShellService.START_IN_USE_BY_OTHER -> "app_in_use_by_other_task"
        ShellService.START_NOT_FOUND -> "app_not_found"
        ShellService.START_USER_NOT_ALLOWED -> "copy_not_found"
        ShellService.START_UNRESOLVED -> unresolved ?: "launch_failed"
        ShellService.START_INVALID_LINK -> "own_page_not_allowed"
        else -> "launch_failed"
    }
}
