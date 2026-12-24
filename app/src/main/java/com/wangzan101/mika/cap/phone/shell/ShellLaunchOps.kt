package com.wangzan101.mika.cap.phone.shell

import com.wangzan101.mika.diag.MikaLog
import android.annotation.SuppressLint
import android.app.ActivityOptions
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.os.Bundle
import android.os.UserHandle
import android.os.UserManager
import android.view.Display
import com.wangzan101.mika.core.screen.uistate.AppCopies
import com.wangzan101.mika.cap.phone.shell.ShellService.Companion.TAG
import com.wangzan101.mika.cap.phone.shell.ShellService.Companion.AGENT_TASK_FLAGS
import com.wangzan101.mika.cap.phone.shell.ShellService.Companion.AM_EXCLUDE_FROM_RECENTS
import com.wangzan101.mika.cap.phone.shell.ShellService.Companion.PER_USER_RANGE
import com.wangzan101.mika.cap.phone.shell.ShellService.Companion.START_OK
import com.wangzan101.mika.cap.phone.shell.ShellService.Companion.START_IN_USE_ON_MAIN
import com.wangzan101.mika.cap.phone.shell.ShellService.Companion.START_NOT_FOUND
import com.wangzan101.mika.cap.phone.shell.ShellService.Companion.START_ERROR
import com.wangzan101.mika.cap.phone.shell.ShellService.Companion.START_OK_COLD_IGNORED
import com.wangzan101.mika.cap.phone.shell.ShellService.Companion.START_INVALID_LINK
import com.wangzan101.mika.cap.phone.shell.ShellService.Companion.START_IN_USE_BY_OTHER
import com.wangzan101.mika.cap.phone.shell.ShellService.Companion.START_UNRESOLVED
import com.wangzan101.mika.cap.phone.shell.ShellService.Companion.START_TARGET_ON_MAIN
import com.wangzan101.mika.cap.phone.shell.ShellService.Companion.START_LEAKED_TO_MAIN
import com.wangzan101.mika.cap.phone.shell.ShellService.Companion.START_LAUNCH_UNKNOWN
import com.wangzan101.mika.cap.phone.shell.ShellService.Companion.PROFILE_API_VISIBILITY_HIDDEN
import com.wangzan101.mika.cap.phone.shell.ShellService.Companion.TASK_INFO
import com.wangzan101.mika.cap.phone.shell.ShellService.Companion.MAX_TASKS
import com.wangzan101.mika.cap.phone.shell.ShellService.Companion.USER_CURRENT
import com.wangzan101.mika.cap.phone.shell.ShellService.Companion.sameCopy

// 助手服务:启动应用、链接与分享、系统动作、分身与多用户、自家页面
/**
 * 以 shell 包名调 IActivityTaskManager.startActivityAsUser([ShellService.startActivityAsUser]),带 [options](落在哪块屏)。
 * 系统接下了(结果 >= 0)为 true;拒绝时记下结果码([what] 标明是哪一次启动)、返回 false。接口不可用时抛出,由调用方退回别的路。
 */
/**
 * 往 [displayId] 启动用的 ActivityOptions。主屏灭着时先唤醒 Mika 这块屏所在的组(见 [DisplayAwake.beforeUse]),
 * 不然 App 落在睡着的屏上,启动后点不动。
 */
// Lancamento virtual NUNCA cria cartao nos recentes do dono (regressao
// Dev2 103 / comportamento Manus antigo): EXCLUDE_FROM_RECENTS no intent raiz
// de toda rota virtual. Sem isso task em display virtual lista nos recentes.
internal fun virtualLaunchFlags(): Int = AGENT_TASK_FLAGS

internal fun ShellService.launchOptions(displayId: Int): ActivityOptions {
    awake.beforeUse(displayId)
    return ActivityOptions.makeBasic().setLaunchDisplayId(displayId)
}

internal fun ShellService.startAsShell(intent: Intent, resolvedType: String?, options: Bundle, userId: Int, what: String): Boolean {
    // (caller, callingPackage, callingFeatureId, intent, resolvedType, resultTo, resultWho,
    //  requestCode, flags, profilerInfo, options, userId)
    val result = startActivityAsUser.invoke(
        taskManager, null, ShellContext.SHELL_PACKAGE, null, intent, resolvedType, null, null,
        0, 0, null, options, userId,
    ) as Int
    if (result < 0) MikaLog.w(TAG, "startActivityAsUser($what) -> $result")
    return result >= 0
}

/**
 * 启动前的占用检查:[onMain] 为真(用户在主屏用着)→ [START_IN_USE_ON_MAIN];[packages] 在 Mika 另一块屏上
 * ([userId] 不为空时只看那份用户里的)→ [START_IN_USE_BY_OTHER];都没有为 null。
 * 看不清任务状态时为 [START_ERROR]:宁可不启动,也不冒险打扰用户。
 */
internal inline fun ShellService.inUseCode(packages: Collection<String>, displayId: Int, userId: Int? = null, onMain: () -> Boolean): Int? = try {
    when {
        onMain() -> START_IN_USE_ON_MAIN
        onOtherOwnDisplay(packages, displayId, userId) -> START_IN_USE_BY_OTHER
        else -> null
    }
} catch (t: Throwable) {
    MikaLog.e(TAG, "cannot inspect main-screen tasks", t)
    START_ERROR
}

/** 能接链接或系统动作的这些包里,有一个在主屏有任务(规则见 [ShellLinks.inUse])。 */
internal fun ShellService.linkInUseOnMain(packages: List<String>): Boolean =
    ShellLinks.inUse(packages, tasksOn(Display.DEFAULT_DISPLAY).flatMap(::packagesOf).toSet())

/**
 * 在 [userId] 那份用户里启动 [packageName](见 [startApp]);占用只看这一份(包名 + 用户)。
 * [userId] 是 Mika 自己的用户时按原来的方式启动(USER_CURRENT、包管理器给的入口);别的用户先在那份用户里查启动入口,
 * 再以那份用户启动,接口不可用时退回 `am start --user`。
 */
internal fun ShellService.start(displayId: Int, packageName: String, userId: Int): Int = synchronized(launchLock) {
    if (!ownDisplay(displayId)) return START_ERROR
    val mainVisibleBefore = runCatching { mainVisibleTaskIds() }.getOrElse { return START_ERROR }
    inUseCode(listOf(packageName), displayId, userId) { inUseOnMainScreen(packageName, userId) }?.let { return it }
    // Task visível na principal: o dono está usando, recusa. Task só atrás: puxa
    // de volta pra virtual (resumeKept / Manus 96) e só então lança.
    preLaunchRefusal(packageName, userId, displayId)?.let { return it }
    val beforeRows = runCatching { targetRows(packageName, userId) }.getOrElse { return START_ERROR }
    val beforeRecents = runCatching { recentRows(userId) }.getOrElse { return START_ERROR }
    logTaskDump("before", packageName, userId, beforeRows, beforeRecents)
    val intent = launchIntent(packageName, userId) ?: return START_NOT_FOUND
    intent.addFlags(virtualLaunchFlags())
    val options = launchOptions(displayId).toBundle()
    // TOCTOU: revalida imediatamente antes do intent (residual honesto: corrida
    // dono-abre-no-meio entre esta leitura e o start e indistinguivel sem
    // identidade de task; pos-lancamento pega vazamento e nao declara sucesso).
    preLaunchRefusal(packageName, userId, displayId)?.let { return it }
    // 另一份用户里的先走桌面打开图标的那条路:有的系统对程序启动的另一份先弹「用哪一个打开」,桌面这条路不弹
    val component = intent.component
    // Clone/outro user: só shell/am com EXCLUDE_FROM_RECENTS; falha fechada.
    val ok = try {
        startAsShell(intent, null, options, if (userId == myUser) USER_CURRENT else userId, "$packageName, user $userId")
    } catch (t: Throwable) {
        MikaLog.w(TAG, "startActivityAsUser unavailable, falling back to am start", t)
        val flat = intent.component?.flattenToShortString() ?: return START_NOT_FOUND
        val user = if (userId == myUser) emptyArray() else arrayOf("--user", "$userId")
        exec("am", "start", *user, "--display", "$displayId", "--activity-exclude-from-recents", "-n", flat) == 0
    }
    if (!ok) return START_ERROR
    verifyOnVirtual(displayId, packageName, userId, mainVisibleBefore, beforeRows, beforeRecents)
}

/** Tasks da cópia-alvo ([packageName]+[userId]) em todos os displays, p/ [VirtualLaunchGuard]. */
internal fun ShellService.targetRows(packageName: String, userId: Int): List<VirtualLaunchGuard.Row> {
    val displayField = TASK_INFO.getField("displayId")
    val visibleField = runCatching { TASK_INFO.getField("isVisible") }.getOrNull()
    // Inspecao cega = recusar: sem userId legivel nao da pra separar clone 999
    // nem provar ausencia na principal. Lanca; chamador fail-closed.
    val userField = TASK_INFO.getField("userId")
    val idField = TASK_INFO.getField("taskId")
    val rows = allTasks().filter {
        packageName in packagesOf(it) && userField.getInt(it) == userId
    }
    // isVisible ausente: fail-closed pela ordem (1ª task de cada display = visível,
    // mesmo fallback de inUseOnMainScreen) — nunca tratar visível como atrás.
    val seenDisplays = HashSet<Int>()
    return rows.map {
        val display = displayField.getInt(it)
        val firstOnDisplay = seenDisplays.add(display)
        VirtualLaunchGuard.Row(display, visibleField?.getBoolean(it) ?: firstOnDisplay, idField.getInt(it), userField.getInt(it))
    }
}

/** Ids das tasks visíveis na principal agora (snapshot p/ detectar chooser vazado). */
internal fun ShellService.mainVisibleTaskIds(): Set<Int> = visibleTaskIds(Display.DEFAULT_DISPLAY)

internal fun ShellService.visibleTaskIds(displayId: Int): Set<Int> {
    val idField = TASK_INFO.getField("taskId")
    val visibleField = runCatching { TASK_INFO.getField("isVisible") }.getOrNull()
    return tasksOn(displayId).withIndex()
        .filter { (index, task) -> visibleField?.getBoolean(task) ?: (index == 0) }
        .map { idField.getInt(it.value) }.toSet()
}

/** Visível na principal recusa. Só atrás: puxa pra virtual; se ainda restar na principal, recusa. */
internal fun ShellService.preLaunchRefusal(packageName: String, userId: Int, displayId: Int): Int? = try {
    when (VirtualLaunchGuard.preLaunch(targetRows(packageName, userId), Display.DEFAULT_DISPLAY)) {
        VirtualLaunchGuard.PreLaunch.IN_USE_ON_MAIN -> START_TARGET_ON_MAIN
        VirtualLaunchGuard.PreLaunch.MOVE_FROM_MAIN -> {
            if (!pullHiddenFromMain(displayId, packageName, userId)) START_TARGET_ON_MAIN
            else if (targetRows(packageName, userId).any { it.displayId == Display.DEFAULT_DISPLAY }) START_TARGET_ON_MAIN
            else null
        }
        VirtualLaunchGuard.PreLaunch.PROCEED -> null
    }
} catch (t: Throwable) {
    MikaLog.e(TAG, "virtual launch: cannot inspect $packageName before launch; refusing", t)
    START_ERROR
}

/** Handlers visíveis na principal recusam. Handler só atrás é puxado pra virtual. */
internal fun ShellService.handlersRefusal(handlers: Collection<String>, displayId: Int): Int? {
    for (h in handlers) {
        val rows = try { targetRowsAnyUser(h) } catch (t: Throwable) {
            MikaLog.e(TAG, "virtual launch: cannot inspect handler $h (any user); refusing", t); return START_ERROR }
        if (rows.any { it.displayId == Display.DEFAULT_DISPLAY && it.visible }) return START_TARGET_ON_MAIN
        val hidden = rows.filter { it.displayId == Display.DEFAULT_DISPLAY && !it.visible }
        if (hidden.isNotEmpty() && hidden.any { !moveRoot(it.taskId, displayId) }) return START_TARGET_ON_MAIN
        val after = try { targetRowsAnyUser(h) } catch (t: Throwable) {
            MikaLog.e(TAG, "virtual launch: cannot recheck handler $h; refusing", t); return START_ERROR }
        if (after.any { it.displayId == Display.DEFAULT_DISPLAY }) return START_TARGET_ON_MAIN
    }
    return null
}

/** Tasks do pacote em qualquer usuario, com identidade (taskId+userId). */
internal fun ShellService.targetRowsAnyUser(packageName: String): List<VirtualLaunchGuard.Row> {
    val displayField = TASK_INFO.getField("displayId"); val idField = TASK_INFO.getField("taskId")
    val userField = TASK_INFO.getField("userId")
    val visibleField = runCatching { TASK_INFO.getField("isVisible") }.getOrNull()
    val rows = allTasks().filter { packageName in packagesOf(it) }
    val seen = HashSet<Int>()
    return rows.map { val d = displayField.getInt(it)
        VirtualLaunchGuard.Row(d, visibleField?.getBoolean(it) ?: seen.add(d), idField.getInt(it), userField.getInt(it)) }
}

/** Recentes do usuario via IActivityTaskManager.getRecentTasks (shell tem
 * REAL_GET_TASKS). Ilegivel lanca: chamador recusa fail-closed. */
internal fun ShellService.recentRows(userId: Int): List<VirtualLaunchGuard.RecentRow> {
    val m = taskManager.javaClass.methods.firstOrNull {
        it.name == "getRecentTasks" && it.parameterTypes.size == 3 }
        ?: throw IllegalStateException("getRecentTasks unavailable")
    // Retorno e ParceledListSlice<RecentTaskInfo>, nao List (critico): desembrulha getList().
    val slice = m.invoke(taskManager, 500, 0, userId)
        ?: throw IllegalStateException("getRecentTasks returned null")
    val tasks = (slice as? List<*>) ?: slice.javaClass.getMethod("getList").invoke(slice) as? List<*>
        ?: throw IllegalStateException("getRecentTasks slice unreadable")
    val idField = TASK_INFO.getField("taskId"); val userField = TASK_INFO.getField("userId")
    return tasks.filterNotNull().flatMap { t ->
        packagesOf(t).distinct().map { pkg ->
            VirtualLaunchGuard.RecentRow(idField.getInt(t), userField.getInt(t), pkg) }
    }
}

/** Dump de prova antes/durante/depois: taskId/display/user + recentes, com relogio. */
internal fun ShellService.logTaskDump(phase: String, packageName: String, userId: Int,
    rows: List<VirtualLaunchGuard.Row>, recents: List<VirtualLaunchGuard.RecentRow>) {
    Log.i(TAG, "taskdump phase=$phase t=${SystemClock.elapsedRealtime()} pkg=$packageName user=$userId " +
        "tasks=${rows.map { "${it.taskId}@d${it.displayId}/u${it.userId}/v${it.visible}" }} " +
        "recents=${recents.filter { it.packageName == packageName }.map { "${it.taskId}/u${it.userId}" }}")
}

/**
 * Pos-lancamento: sucesso so apos janela tardia estavel (80 polls/25ms = 2s
 * visivel na virtual, teto 10s) sem task-alvo nem task nova visivel na
 * principal. Vazou = START_LEAKED_TO_MAIN (nao-retry), sem tocar/mover nada
 * na tela do dono (resgate nao desfaz exposicao). Timeout = START_ERROR.
 * Amostragem densa, nao prova continua formal.
 */
internal fun ShellService.verifyOnVirtual(
    displayId: Int, packageName: String, userId: Int,
    mainVisibleBefore: Set<Int> = mainVisibleTaskIds(),
    beforeRows: List<VirtualLaunchGuard.Row> = emptyList(),
    beforeRecents: List<VirtualLaunchGuard.RecentRow>? = null,
): Int {
    val beforeIds = beforeRows.map { it.taskId }.toSet()
    val beforeVisibleVirtual = beforeRows.filter { it.displayId == displayId && it.visible }.map { it.taskId }.toSet()
    var stableOk = 0
    val deadline = System.currentTimeMillis() + 10_000
    while (System.currentTimeMillis() < deadline) {
        val rows = runCatching { targetRows(packageName, userId) }.getOrElse { return START_LAUNCH_UNKNOWN }
        val newOnMain = runCatching { mainVisibleTaskIds() - mainVisibleBefore }.getOrElse { return START_LAUNCH_UNKNOWN }
        if (rows.any { it.displayId == Display.DEFAULT_DISPLAY } || newOnMain.isNotEmpty()) {
            MikaLog.e(TAG, "virtual launch LEAK: $packageName targetOnMain=${rows.any { it.displayId == Display.DEFAULT_DISPLAY }} newVisibleOnMain=$newOnMain; not touching owner screen, do-not-retry")
            return START_LEAKED_TO_MAIN
        }
        when (VirtualLaunchGuard.postLaunch(rows, Display.DEFAULT_DISPLAY, displayId, beforeIds, beforeVisibleVirtual)) {
            VirtualLaunchGuard.PostLaunch.OK -> {
                ++stableOk
                if (beforeRecents != null) {
                    val mid = runCatching { recentRows(userId) }.getOrElse { return START_LAUNCH_UNKNOWN }
                    if (VirtualLaunchGuard.recentsLeaked(beforeRecents, mid, packageName, userId)) {
                        logTaskDump("during", packageName, userId, rows, mid)
                        MikaLog.e(TAG, "virtual launch RECENTS LEAK during window: $packageName; do-not-retry")
                        return START_LEAKED_TO_MAIN
                    }
                }
                if (stableOk >= 80) {
                    // Prova final: nenhum cartao novo do alvo nos recentes.
                    if (beforeRecents != null) {
                        val nowRecents = runCatching { recentRows(userId) }.getOrElse { return START_LAUNCH_UNKNOWN }
                        logTaskDump("after", packageName, userId, rows, nowRecents)
                        if (VirtualLaunchGuard.recentsLeaked(beforeRecents, nowRecents, packageName, userId)) {
                            MikaLog.e(TAG, "virtual launch RECENTS LEAK: $packageName new card in owner recents; do-not-retry")
                            return START_LEAKED_TO_MAIN
                        }
                    }
                    return START_OK
                } else Thread.sleep(25)
            }
            VirtualLaunchGuard.PostLaunch.NO_TASK_YET -> { stableOk = 0; Thread.sleep(25) }
            VirtualLaunchGuard.PostLaunch.LEAKED_TO_MAIN -> return START_LEAKED_TO_MAIN
        }
    }
    return START_LAUNCH_UNKNOWN
}

/** Pos-lancamento p/ link/share/system: o handler certo visivel na virtual, nenhum na principal, sem cartao novo nos recentes. */
internal fun ShellService.verifyHandlersOnVirtual(
    displayId: Int, handlers: Collection<String>, mainVisibleBefore: Set<Int>,
    virtualVisibleBefore: Set<Int> = emptySet(),
    beforeRecents: List<VirtualLaunchGuard.RecentRow>? = null,
    userId: Int = myUser,
): Int {
    var stableOk = 0
    val deadline = System.currentTimeMillis() + 10_000
    while (System.currentTimeMillis() < deadline) {
        val newOnMain = runCatching { mainVisibleTaskIds() - mainVisibleBefore }.getOrElse { return START_LAUNCH_UNKNOWN }
        var anyMain = false
        for (h in handlers) {
            val rows = runCatching { targetRowsAnyUser(h) }.getOrElse { return START_LAUNCH_UNKNOWN }
            if (rows.any { it.displayId == Display.DEFAULT_DISPLAY }) anyMain = true
        }
        if (anyMain || newOnMain.isNotEmpty()) {
            MikaLog.e(TAG, "virtual launch LEAK: handlers=$handlers anyMain=$anyMain newVisibleOnMain=$newOnMain; do-not-retry")
            return START_LEAKED_TO_MAIN
        }
        val virtualVisibleNow = runCatching { visibleTaskIds(displayId) }
            .getOrElse { return START_LAUNCH_UNKNOWN }
        val handlerRows = handlers.flatMap { h -> runCatching { targetRowsAnyUser(h) }.getOrElse { return START_LAUNCH_UNKNOWN } }
        when (VirtualLaunchGuard.handlerPostLaunch(handlerRows, Display.DEFAULT_DISPLAY, displayId, virtualVisibleBefore, virtualVisibleNow)) {
            VirtualLaunchGuard.PostLaunch.OK -> {
                ++stableOk
                if (beforeRecents != null) {
                    val nowRecents = runCatching { recentRows(userId) }.getOrElse { return START_LAUNCH_UNKNOWN }
                    if (handlers.any { VirtualLaunchGuard.recentsLeaked(beforeRecents, nowRecents, it, userId) }) {
                        MikaLog.e(TAG, "virtual launch RECENTS LEAK: handlers=$handlers; do-not-retry")
                        return START_LEAKED_TO_MAIN
                    }
                }
                if (stableOk >= 80) return START_OK
            }
            VirtualLaunchGuard.PostLaunch.LEAKED_TO_MAIN -> return START_LEAKED_TO_MAIN
            VirtualLaunchGuard.PostLaunch.NO_TASK_YET -> stableOk = 0
        }
        Thread.sleep(25)
    }
    return START_LAUNCH_UNKNOWN
}

/**
 * 打开 [packageName] 用的 intent:Mika 自己的用户里就是包管理器给的入口;别的用户里查那份用户的启动页
 * (隐藏接口 queryIntentActivitiesAsUser,不行改问 `cmd package query-activities --user`)。查不到为 null。
 */
@SuppressLint("PrivateApi")
internal fun ShellService.launchIntent(packageName: String, userId: Int): Intent? {
    if (userId == myUser) return context.packageManager.getLaunchIntentForPackage(packageName)
    val query = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(packageName)
    val found = try {
        val pm = context.packageManager
        val m = pm.javaClass.getMethod("queryIntentActivitiesAsUser", Intent::class.java, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
        (m.invoke(pm, query, 0, userId) as List<*>).filterIsInstance<ResolveInfo>().map { it.activityInfo.packageName to it.activityInfo.name }
    } catch (t: Throwable) {
        MikaLog.w(TAG, "queryIntentActivitiesAsUser failed, asking the package service", t)
        val args = ActivityQuery.args(Intent.ACTION_MAIN, category = Intent.CATEGORY_LAUNCHER, packageName = packageName, user = "$userId")
        sh(*args.toTypedArray()).takeIf { it.first == 0 }?.second?.let(ActivityQuery::parse)
    }
    val (pkg, cls) = found?.firstOrNull { it.first == packageName } ?: return null
    return Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setComponent(ComponentName(pkg, cls))
}

/** 这些包里有在 Mika 另一块屏(不是 [displayId])上的任务:那是别的任务正在用的 App。[userId] 不为空时只看那份用户里的。 */
internal fun ShellService.onOtherOwnDisplay(packages: Collection<String>, displayId: Int, userId: Int? = null): Boolean {
    val others = synchronized(displays) { displays.keys.toSet() } - displayId
    if (others.isEmpty()) return false
    val displayField = TASK_INFO.getField("displayId")
    return allTasks().any { t -> displayField.getInt(t) in others && packages.any { isCopy(t, it, userId) } }
}

/** 任务是 [packageName] 在 [userId] 那份用户里的那份(规则见 [sameCopy])。 */
internal fun ShellService.isCopy(task: Any, packageName: String, userId: Int?): Boolean =
    sameCopy(packagesOf(task), runCatching { TASK_INFO.getField("userId").getInt(task) }.getOrNull(), packageName, userId)

/** [restartApp] 作用在 [userId] 那份用户里的那份:只看这一份的任务、只结束这份用户里的进程,装在别的用户里的另一份不动。 */
internal fun ShellService.restart(displayId: Int, packageName: String, userId: Int): Int = synchronized(launchLock) {
    // 不是自己建的屏(含主屏)一律不动,更不能先结束进程
    if (!ownDisplay(displayId)) return START_ERROR
    val decision = try {
        // 别的任务正在 Mika 另一块屏上用它:绝不结束它的进程
        if (onOtherOwnDisplay(listOf(packageName), displayId, userId)) return START_IN_USE_BY_OTHER
        // 要从头开:上次任务留在主屏后面的那份是 Mika 自己留下的,先关掉,不算用户的状态
        dropKept(packageName, userId)
        val displayField = TASK_INFO.getField("displayId")
        val taskDisplays = allTasks().filter { isCopy(it, packageName, userId) }.map { displayField.getInt(it) }
        ColdStart.decide(taskDisplays, displayId, inUseOnMainScreen(packageName, userId))
    } catch (t: Throwable) {
        MikaLog.e(TAG, "cannot inspect tasks", t)
        return START_ERROR
    }
    if (launchIntent(packageName, userId) == null) return START_NOT_FOUND
    when (decision) {
        ColdStart.IN_USE -> START_IN_USE_ON_MAIN
        ColdStart.WARM -> start(displayId, packageName, userId).let { if (it == START_OK) START_OK_COLD_IGNORED else it }
        ColdStart.RESTART -> {
            val user = if (userId == myUser) "current" else "$userId"
            if (exec("am", "force-stop", "--user", user, packageName) != 0) return START_ERROR
            start(displayId, packageName, userId)
        }
    }
}

/**
 * 这台手机的用户,按安卓原版的 UserInfo / UserProperties 读(隐藏接口反射):标记、类型、资料组、是否在运行、安静模式、
 * 是否和当前用户共用媒体、是否对别的 App 隐藏。读不到用户列表为 null;单项读不到的留空(按不满足算,见 [AppCopies])。
 */
@SuppressLint("PrivateApi")
internal fun ShellService.users(): List<AppCopies.User>? {
    val um = runCatching { context.getSystemService(UserManager::class.java) }.getOrNull()
        ?: UserManager::class.java.getMethod("get", Context::class.java).invoke(null, context) as UserManager
    val list = (runCatching { um.javaClass.getMethod("getAliveUsers").invoke(um) }.getOrNull()
        ?: runCatching { um.javaClass.getMethod("getUsers").invoke(um) }.getOrNull()) as? List<*> ?: return null
    val info = Class.forName("android.content.pm.UserInfo")
    // 系统自己给标记起的名字(dumpsys user 用的同一个 UserInfo.flagsToString,含系统自定义的标记);反射不行时读 dumpsys user
    val flagsToString = runCatching { info.getMethod("flagsToString", Int::class.javaPrimitiveType) }.getOrNull()
    val dumped by lazy { sh("dumpsys", "user").takeIf { it.first == 0 }?.second?.let(AppCopies::parseDumpsys).orEmpty() }
    return list.filterNotNull().map { u ->
        val id = info.getField("id").getInt(u)
        val flags = info.getField("flags").getInt(u)
        val handle = UserHandle.getUserHandleForUid(id * PER_USER_RANGE)
        val props = runCatching { um.javaClass.getMethod("getUserProperties", UserHandle::class.java).invoke(um, handle) }.getOrNull()
        fun prop(name: String): Any? = props?.let { p -> runCatching { p.javaClass.getMethod(name).invoke(p) }.getOrNull() }
        val names = flagsToString?.let { m -> runCatching { (m.invoke(null, flags) as? String)?.let(::flagNames) }.getOrNull() }
            ?: dumped[id]?.flagNames
        val group = runCatching { info.getField("profileGroupId").getInt(u) }.getOrDefault(AppCopies.NO_PROFILE_GROUP)
        val running = runCatching { um.isUserRunning(handle) }.getOrDefault(false)
        AppCopies.User(
            id = id,
            flags = flags,
            type = runCatching { info.getField("userType").get(u) as? String }.getOrNull(),
            profileGroupId = group,
            running = running,
            unlocked = running && runCatching { um.isUserUnlocked(handle) }.getOrDefault(false),
            quiet = runCatching { um.isQuietModeEnabled(handle) }.getOrDefault(false),
            mediaShared = prop("isMediaSharedWithParent") as? Boolean,
            hidden = (prop("getProfileApiVisibility") as? Int)?.let { it == PROFILE_API_VISIBILITY_HIDDEN },
            flagNames = names,
            // dumpsys 里的 parentId 就是资料组(不是自己、也不是「不在组里」时才写);读到了一并带上
            parentId = group.takeIf { it != id && it != AppCopies.NO_PROFILE_GROUP } ?: if (flagsToString == null) dumped[id]?.parentId else null,
        )
    }
}

/** flagsToString 的结果(如 "CLONED_PROFILE|FULL|INITIALIZED",有的版本带花括号)拆成名字。 */
internal fun ShellService.flagNames(s: String): List<String> = s.trim('{', '}', ' ').split('|', ' ', ',').map(String::trim).filter(String::isNotEmpty)

/**
 * 以 shell 身份把 Mika 的兼容性自检页([SystemIntents.OWN_PAGE_CLASS])开到这块屏,和 [startApp] 同一条路
 * (startActivityAsUser 带 setLaunchDisplayId,不行退回 `am start --display`)。那一页只对持有 INTERACT_ACROSS_USERS_FULL 的
 * 调用方开放(shell 有,普通 App 没有);shell 启动不受后台启动页面的限制。包名必须是 Mika 自己的,别的组件一律不开。
 */
internal fun ShellService.startOwnPage(displayId: Int, intent: Intent): Int {
    val component = intent.component ?: return START_INVALID_LINK
    val mine = runCatching { context.packageManager.getPackagesForUid(allowedUid)?.toList() }.getOrNull().orEmpty()
    // 只有 Mika 调得到这个服务;包名再核一次(查不到 Mika 的包名时只认类名)
    if (component.className != SystemIntents.OWN_PAGE_CLASS || (mine.isNotEmpty() && component.packageName !in mine)) return START_INVALID_LINK
    // 每次都从头开一页:旧的那一页连同它的任务清掉,新的一定在 Mika 屏的最上面
    val mainVisibleBefore = runCatching { mainVisibleTaskIds() }.getOrElse { return START_ERROR }
    val beforeRows = runCatching { targetRows(component.packageName, myUser) }.getOrElse { return START_ERROR }
    val beforeRecents = runCatching { recentRows(myUser) }.getOrElse { return START_ERROR }
    val page = Intent().setComponent(component).addFlags(virtualLaunchFlags() or Intent.FLAG_ACTIVITY_CLEAR_TASK)
    val options = launchOptions(displayId).toBundle()
    val ok = try {
        startAsShell(page, null, options, USER_CURRENT, "own page")
    } catch (t: Throwable) {
        MikaLog.w(TAG, "startActivityAsUser unavailable, falling back to am start", t)
        exec("am", "start", "--display", "$displayId", "--activity-clear-task", AM_EXCLUDE_FROM_RECENTS, "-n", component.flattenToShortString()) == 0
    }
    if (!ok) return START_ERROR
    return verifyOnVirtual(displayId, component.packageName, myUser, mainVisibleBefore, beforeRows, beforeRecents)
}

/**
 * 能接 [intent] 的页面,(包名, 完整类名)。系统接口在这一侧查不了时改问系统服务(见 [ActivityQuery]);都不行时为 null。
 * [type] 是 intent 的数据类型(命令里要单独给)。
 */
internal fun ShellService.activitiesFor(intent: Intent, type: String?): List<Pair<String, String>>? = try {
    // 没导出的页面查得到却启动不了(带包名查时会混进来,如淘宝的搜索结果页):当作没人接
    context.packageManager.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY)
        .filter { it.activityInfo.exported }
        .map { it.activityInfo.packageName to it.activityInfo.name }
} catch (t: Throwable) {
    MikaLog.w(TAG, "queryIntentActivities failed, asking the package service", t)
    val args = ActivityQuery.args(intent.action!!, type, intent.dataString, intent.categories?.firstOrNull(), intent.`package`)
    sh(*args.toTypedArray()).takeIf { it.first == 0 }?.second?.let(ActivityQuery::parse)
        .also { if (it == null) MikaLog.e(TAG, "cannot resolve ${intent.action}") }
}

internal fun ShellService.packagesOf(task: Any): List<String> = listOf("baseActivity", "topActivity").mapNotNull {
    (TASK_INFO.getField(it).get(task) as? ComponentName)?.packageName
}

/** [ShellService.startView] 的实现。 */
internal fun ShellService.launchView(displayId: Int, action: String?, uri: String?, packageName: String?): Int = synchronized(launchLock) {
    if (!ownDisplay(displayId)) return START_ERROR
    ShellLinks.refuse(action, uri, packageName)?.let { return it }
    val intent = Intent(action ?: Intent.ACTION_VIEW).addFlags(virtualLaunchFlags())
    uri?.let { intent.data = Uri.parse(it) }
    packageName?.let { intent.setPackage(it) }
    // 网页式链接只交给声明了可从链接打开的页面,不碰 App 的内部页面
    if (action == null) intent.addCategory(Intent.CATEGORY_BROWSABLE)
    val candidates = activitiesFor(intent, null) ?: return START_ERROR
    if (candidates.isEmpty()) return START_UNRESOLVED
    val handlers = candidates.map { it.first }.distinct()
    inUseCode(handlers, displayId) { linkInUseOnMain(handlers) }?.let { return it }
    handlersRefusal(handlers, displayId)?.let { return it }
    val mainVisibleBefore = runCatching { mainVisibleTaskIds() }.getOrElse { return START_ERROR }
    val virtualVisibleBefore = runCatching { visibleTaskIds(displayId) }.getOrElse { return START_ERROR }
    val beforeRecents = runCatching { recentRows(myUser) }.getOrElse { return START_ERROR }
    candidates.singleOrNull()?.let { (pkg, cls) -> intent.component = ComponentName(pkg, cls) }
    handlersRefusal(handlers, displayId)?.let { return it }
    val options = launchOptions(displayId).toBundle()
    val ok = try {
        startAsShell(intent, null, options, USER_CURRENT, "link")
    } catch (t: Throwable) {
        MikaLog.w(TAG, "startActivityAsUser unavailable, falling back to am start", t)
        val target = intent.component?.let { listOf("-n", it.flattenToShortString()) }
            ?: (listOf("-a", intent.action!!) + listOfNotNull(uri?.let { "-d" }, uri) + listOfNotNull(packageName?.let { "-p" }, packageName) +
                (if (action == null) listOf("-c", Intent.CATEGORY_BROWSABLE) else emptyList()))
        exec("am", "start", "--display", "$displayId", "--activity-exclude-from-recents", *target.toTypedArray()) == 0
    }
    if (!ok) return START_ERROR
    verifyHandlersOnVirtual(displayId, handlers, mainVisibleBefore, virtualVisibleBefore, beforeRecents)
}

/** [ShellService.startShare] 的实现。 */
internal fun ShellService.launchShare(displayId: Int, packageName: String, text: String): Int = synchronized(launchLock) {
    if (!ownDisplay(displayId)) return START_ERROR
    val intent = ShareIntent.of(packageName, text).addFlags(virtualLaunchFlags())
    val candidates = activitiesFor(intent, ShareIntent.TYPE) ?: return START_ERROR
    if (candidates.isEmpty()) return START_UNRESOLVED
    inUseCode(listOf(packageName), displayId) { inUseOnMainScreen(packageName) }?.let { return it }
    handlersRefusal(listOf(packageName), displayId)?.let { return it }
    val mainVisibleBefore = runCatching { mainVisibleTaskIds() }.getOrElse { return START_ERROR }
    val beforeRows = runCatching { targetRows(packageName, myUser) }.getOrElse { return START_ERROR }
    val beforeRecents = runCatching { recentRows(myUser) }.getOrElse { return START_ERROR }
    candidates.singleOrNull()?.let { (pkg, cls) -> intent.component = ComponentName(pkg, cls) }
    handlersRefusal(listOf(packageName), displayId)?.let { return it }
    val options = launchOptions(displayId).toBundle()
    val ok = try {
        startAsShell(intent, ShareIntent.TYPE, options, USER_CURRENT, "share")
    } catch (t: Throwable) {
        MikaLog.w(TAG, "startActivityAsUser unavailable, falling back to am start", t)
        exec(*ShareIntent.amArgs(displayId, packageName, text, intent.component?.flattenToShortString()).toTypedArray()) == 0
    }
    if (!ok) return START_ERROR
    verifyOnVirtual(displayId, packageName, myUser, mainVisibleBefore, beforeRows, beforeRecents)
}

/** [ShellService.startShareFile] 的实现。 */
internal fun ShellService.launchShareFile(displayId: Int, packageName: String, uri: String, mime: String, text: String): Int = synchronized(launchLock) {
    if (!ownDisplay(displayId)) return START_ERROR
    val target = Uri.parse(uri)
    val intent = ShareIntent.ofFile(packageName, target, mime, text).addFlags(virtualLaunchFlags())
    val candidates = activitiesFor(intent, mime) ?: return START_ERROR
    if (candidates.isEmpty()) return START_UNRESOLVED
    inUseCode(listOf(packageName), displayId) { inUseOnMainScreen(packageName) }?.let { return it }
    handlersRefusal(listOf(packageName), displayId)?.let { return it }
    val mainVisibleBefore = runCatching { mainVisibleTaskIds() }.getOrElse { return START_ERROR }
    val beforeRows = runCatching { targetRows(packageName, myUser) }.getOrElse { return START_ERROR }
    val beforeRecents = runCatching { recentRows(myUser) }.getOrElse { return START_ERROR }
    candidates.singleOrNull()?.let { (pkg, cls) -> intent.component = ComponentName(pkg, cls) }
    handlersRefusal(listOf(packageName), displayId)?.let { return it }
    val options = launchOptions(displayId).toBundle()
    val ok = try {
        startAsShell(intent, mime, options, USER_CURRENT, "share file")
    } catch (t: Throwable) {
        MikaLog.w(TAG, "startActivityAsUser unavailable, falling back to am start", t)
        exec(*ShareIntent.amArgsFile(displayId, packageName, target, mime, text, intent.component?.flattenToShortString()).toTypedArray()) == 0
    }
    if (!ok) return START_ERROR
    verifyOnVirtual(displayId, packageName, myUser, mainVisibleBefore, beforeRows, beforeRecents)
}

/** [ShellService.startSystemAction] 的实现。 */
internal fun ShellService.launchSystemAction(displayId: Int, intent: Intent, asMika: PendingIntent?): Int = synchronized(launchLock) {
    if (!ownDisplay(displayId)) return START_ERROR
    // Mika 自己的兼容性自检页:以 shell 身份直接开到这块屏
    if (intent.component?.className == SystemIntents.OWN_PAGE_CLASS) return startOwnPage(displayId, intent)
    if (!SystemIntents.allowed(intent.action, intent.dataString)) return START_INVALID_LINK
    intent.addFlags(virtualLaunchFlags())
    val candidates = activitiesFor(intent, intent.type) ?: return START_ERROR
    if (candidates.isEmpty()) return START_UNRESOLVED
    val handlers = candidates.map { it.first }.distinct()
    inUseCode(handlers, displayId) { linkInUseOnMain(handlers) }?.let { return it }
    handlersRefusal(handlers, displayId)?.let { return it }
    val mainVisibleBefore = runCatching { mainVisibleTaskIds() }.getOrElse { return START_ERROR }
    val virtualVisibleBefore = runCatching { visibleTaskIds(displayId) }.getOrElse { return START_ERROR }
    val beforeRecents = runCatching { recentRows(myUser) }.getOrElse { return START_ERROR }
    handlersRefusal(handlers, displayId)?.let { return it }
    val options = launchOptions(displayId)
    val asShell = try {
        startAsShell(intent, intent.type, options.toBundle(), USER_CURRENT, "${intent.action}")
    } catch (t: Throwable) {
        MikaLog.w(TAG, "startActivityAsUser(${intent.action}) refused as shell", t)
        false
    }
    if (asShell) return verifyHandlersOnVirtual(displayId, handlers, mainVisibleBefore, virtualVisibleBefore, beforeRecents)
    if (asMika == null) return START_ERROR
    // 安卓 14 起 PendingIntent 的发出方要明说允许它从后台启动页面
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
        options.setPendingIntentBackgroundActivityStartMode(ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED)
    }
    return try {
        asMika.send(context, 0, null, null, null, null, options.toBundle())
        verifyHandlersOnVirtual(displayId, handlers, mainVisibleBefore, virtualVisibleBefore, beforeRecents)
    } catch (t: Throwable) {
        MikaLog.w(TAG, "sending ${intent.action} as Mika failed", t)
        START_ERROR
    }
}
