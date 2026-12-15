package com.wangzan101.mika.shell;

import android.app.PendingIntent;
import android.content.Intent;
import android.os.ParcelFileDescriptor;
import android.os.Bundle;
import android.view.Surface;

// 运行在 shell 身份(uid 2000)进程里的常驻服务:经无线调试拉起的内置助手。
interface IMikaShell {
    int createDisplay(in Surface surface, int width, int height, int dpi) = 1;
    void releaseDisplay(int displayId) = 2;
    // 0=已启动 1=用户正在主屏使用该 App(不启动,不打扰主屏) 2=没有可启动的入口 3=出错
    int startApp(int displayId, String packageName) = 3;
    int topTaskId(int displayId) = 4;
    boolean moveTask(int taskId, int displayId) = 5;
    boolean injectKey(int displayId, int keyCode) = 6;
    boolean injectTap(int displayId, int x, int y) = 7;
    boolean setAudioMuted(String packageName, boolean muted) = 8;
    // 冷启动:先结束该 App 的进程再启动;返回值同 startApp,用户正在主屏使用时不结束、返回 1;
    // App 在 Mika 的屏以外还有任务时不结束,改为普通启动并返回 4
    int restartApp(int displayId, String packageName) = 9;
    // 该包当前的 PLAY_AUDIO 模式(allow/ignore/default…);读不到返回 null
    String getAudioMode(String packageName) = 10;
    // 把 PLAY_AUDIO 设回指定模式;用于 Mika 异常退出后按持久化记录恢复
    boolean setAudioMode(String packageName, String mode) = 11;
    // 任务所在的屏;任务已不存在返回 -1
    int displayOfTask(int taskId) = 12;
    // 任务最上面页面所属的包;任务不存在返回 null
    String packageOfTask(int taskId) = 13;
    // 以 shell 身份把剪贴板设成这段纯文字(不弹系统的「已复制」浮层),供粘贴到只认真实输入的编辑区。
    // 内容标为敏感(API 33+)。第一次设置前记下原剪贴板;读不到原剪贴板时不动它。返回 0=已设置 1=读不到原剪贴板(未改动) 2=出错
    int setClipText(String text) = 14;
    // 还原 setClipText 之前的剪贴板(原先为空则清空);已被用户换掉时不动并视为完成,此刻读不到则保留记录、返回 false 待下次再还原
    boolean restoreClip() = 15;
    // 打开链接或安卓设置页(action 为空时按 VIEW 打开 uri;packageName 限定由哪个 App 打开)。
    // 返回值同 startApp,另有 5=没有 App 能打开 6=链接不允许;解析出的 App 在主屏有任务时不启动、返回 1
    int startView(int displayId, String action, String uri, String packageName) = 17;
    // 该包的任务所在的 Mika 虚拟屏(并行任务查冲突用);不在 Mika 的任何一块屏上返回 -1
    int displayOfPackage(String packageName) = 18;
    // setClipText 之前用户剪贴板的文字(原先为空或不是文字时为空串);没有待还原的返回 null。供 Mika 加密留底,进程被杀后还原
    String savedClipText() = 19;
    // 剪贴板仍是 Mika 放进去的 ours 时,换回用户原来的文字 original(空串则清空);已被用户换掉时不动
    // 已还原、用户已换掉或已不需要还原返回 true;此刻读不到或写入失败返回 false,调用方保留加密留底
    boolean restoreClipText(String original, String ours) = 20;
    // 服务所在进程的 [uid, pid];Mika 收下内置助手的 Binder 前据此确认它就在来交接的那个进程里
    int[] identity() = 21;
    // 撤掉 Mika 这次绑定留下的改动(还原剪贴板、解除静音、释放所有虚拟屏),进程不退出;内置助手解绑时用
    void releaseAll() = 22;
    // 以 shell 身份连 Mika 自己 WebView 的调试套接字(抽象名 webview_devtools_remote_<pid>,pid 须是 Mika 的进程),
    // 把连好的套接字交回;名字不合规矩或连不上返回 null。Mika 自己直连被系统拦下时用
    ParcelFileDescriptor openDevtoolsSocket(String name) = 23;
    // 在本任务已建好的虚拟屏上下文中，以 shell 身份执行命令；返回 exitCode 和 output。
    Bundle runSystemCommand(int displayId, String command) = 24;
    // 当前虚拟屏最上面 Activity 的完整类名；没有任务时返回 null。
    String topActivity(int displayId) = 25;
    // 往这块屏发 Ctrl+键(只放行 A 全选、V 粘贴):0=按下未投递 1=完整按键已投递 2=可能只投递了一部分
    int injectCtrlKey(int displayId, int keyCode) = 26;
    // `pm list users` 的原样输出;出错为 null
    String listUsers() = 27;
    // `pm list packages --user <userId>` 的原样输出;出错为 null
    String listPackages(int userId) = 28;
    // 该包是系统自带的(含更新过的系统 App);查不到返回 false
    boolean isSystemPackage(String packageName) = 29;
    // 把一段文字分享给该包(ACTION_SEND text/plain,EXTRA_TEXT),启动到这块屏;返回值同 startApp,另有 5=该包没有收文字分享的页面;
    // 该包在主屏有任务时不启动、返回 1
    int startShare(int displayId, String packageName, String text) = 30;
    // 从现在起盯着主屏 windowMs:这段时间里主屏最上面换了的任务都记下(见 mainArrivals);返回此刻主屏最上面的任务,没有为 -1。
    // Agent 每个动作之前调:App 不从自己在 Mika 屏上的页面、而是从后台打开另一个 App 时,系统把它放到主屏,Mika 据此认出、挪回来
    int watchMainScreen(int windowMs) = 31;
    // sinceUptimeMs(SystemClock.uptimeMillis)之后主屏冒到最上面的任务,先后排;字段见 MainScreenWatch.toBundle。出错为 null
    Bundle mainArrivals(long sinceUptimeMs) = 32;
    // 任务所属的用户(分身、工作资料是别的用户);任务不存在返回 -1
    int userOfTask(int taskId) = 33;
    // 在 Mika 自己的屏上按一根手指的一笔触摸:times[i] 毫秒(相对按下)时手指在 (xs[i], ys[i]);第一个点按下,最后一个点抬起。
    // 按时间逐个注入,注完才返回(至多约 10 秒);不是 Mika 的屏、参数不对或按下没注入成功返回 false
    boolean injectStroke(int displayId, in int[] xs, in int[] ys, in long[] times) = 34;
    // 系统动作(设闹钟、计时器、打开闹钟列表、打开预填的新日程,见 SystemIntents;别的 intent 一律不启动),启动到这块屏。
    // 先以 shell 身份启动;接手的页面要求 Mika 有的权限(如设闹钟)而 shell 没有时,改为发出 Mika 做好的 asMika(以 Mika 的身份启动、
    // 屏仍是这块)。返回值同 startView:5=没有页面接,6=不在放行之列;接手的 App 在主屏有任务时不启动、返回 1
    int startSystemAction(int displayId, in Intent intent, in PendingIntent asMika) = 35;
    // 以 shell 身份跑一条设置用的命令(授权、无障碍列表等;和经已配对的无线调试跑一样),不限于某块屏;返回 exitCode 和 output。
    // 助手是电脑经 USB 起的、没配对过无线调试时,Mika 的这类命令只能经这里
    Bundle runCommand(String command) = 36;
    // Mika 的进程被杀后助手要不要把它拉起来(RestoreWish.flags:1=拉起来 2=拉起来前写回无障碍服务)。
    // 助手读不到 Mika 的设置,只记最后交来的这一份;Mika 每次交接后和心愿变了时都交一次
    void setRestoreWish(int flags) = 37;
    // 能打开里面 App 的那几份别的用户(分身、工作资料一类;规则见 AppCopies):users=int[] 编号,summary=给诊断信息的一行
    // (编号、标记、类型、资料组,不含名字和装了什么);读不到用户为 null
    Bundle appCopyUsers() = 38;
    // 在另一份用户 userId 里打开该包,启动到这块屏;只认 appCopyUsers 列出的那几份,别的返回 8。返回值同 startApp / restartApp。
    // 主屏、Mika 另一块屏上的占用只看这一份(包名 + 用户):用户在主屏用着本来那份时不挡这一份,反过来也一样。
    // cold 时只结束这份用户里的进程,另一份不动;userId 是 Mika 自己的用户时等同 startApp / restartApp
    int startAppInUser(int displayId, String packageName, int userId, boolean cold) = 39;
    // 该包在 userId 那份用户里的任务所在的 Mika 虚拟屏;不在 Mika 的任何一块屏上返回 -1
    int displayOfPackageInUser(String packageName, int userId) = 40;

    // 主屏设备准备,与虚拟屏按键白名单分开;凭据只经 Binder 传入,不经 shell 命令行。
    boolean wakeDevice() = 41;
    boolean dismissDeviceKeyguard() = 42;
    boolean enterDeviceCredential(int kind, in byte[] credential) = 43;

    // 同 getAudioMode / setAudioMuted / setAudioMode,作用在 userId 那份用户里的那份(分身、工作资料);
    // userId 是 Mika 自己的用户时等同原来的几个。PLAY_AUDIO 按包 + 用户分开设,两份互不影响
    String getAudioModeInUser(String packageName, int userId) = 44;
    boolean setAudioMutedInUser(String packageName, int userId, boolean muted) = 45;
    boolean setAudioModeInUser(String packageName, int userId, String mode) = 46;
    // 该包(userId 那份)在主屏上有看得见的任务,即用户正在主屏用它;看不清主屏时返回 true
    boolean visibleOnMainScreen(String packageName, int userId) = 47;

    // 任务结束:按规则处理这块屏上的 App(见 AppsAfterTask),再释放这块屏。留下的挪到主屏、排在最后面(不到用户眼前),
    // 正在出声的和 close 里的随屏关掉。keep / close 是模型标过的键(包名,另一份为 包名@用户)。
    // 返回 AppsAfterTask.KEY_* :kept=留下的键,closed=关掉的「键:原因」,note=挪不了时的一句原因(可为空)。不是 Mika 的屏为 null
    Bundle finishDisplay(int displayId, in String[] keep, in String[] close) = 48;
    // 安全锁屏还停在通知/指纹页时,做一次定向给 SystemUI 的通用上滑;不含凭据。
    boolean revealDeviceCredential() = 49;

    // 只在 Mika 的虚拟屏、指定的最前面任务里,把可打印 ASCII 作为键盘事件输入;不发送控制字符
    // 0=未发送 1=全部事件已投递 2=投递不确定(可能只输入了前缀)
    int injectAsciiText(int displayId, int taskId, String packageName, String text) = 50;
    // 当前音乐流音量、最大值和静音状态;读不到为 null。
    Bundle musicVolumeState() = 51;

    // Read-only WindowManager protection verdict for a virtual display owned by this helper.
    // 0=unknown, 1=no visible windows, 2=clear, 3=secure.
    int virtualWindowProtection(int displayId) = 52;

    // Opens packageName on the phone's MAIN screen, in front of the user (the owner asked for it; every other launch
    // here goes to a Mika display). Refuses (returns 7) when the app has a task on one of Mika's displays, because the
    // system would only bring that task forward there. 0=started, 2=no launchable entry, 3=error, 7=open on a Mika display.
    int startAppOnMain(String packageName) = 53;

    // 第 57 版:虚拟屏由 App 自己建、自己持有。App 把这块屏交给助手:此后助手可以往上面启动 App、注入输入。
    // 只收虚拟屏(从不收主屏)且创建者就是 Mika 自己的 uid 的屏,别的返回 false;屏随 App 放,助手这边只是「不再动手」,
    // 助手进程死了屏不受影响,新的助手来了再交一次
    boolean adoptDisplay(int displayId) = 54;

    // Build 64: every media session of the phone, in the system's order (the first gets the media keys), read as shell.
    // Parallel arrays: "packages" String[], "states" int[] (PlaybackState.STATE_*), "actions"
    // long[], "titles"/"artists"/"errors" String[] (null entries allowed). Build 70 adds "positions"/"durations"/
    // "positionUpdatedAts" long[] (ms; -1/0 = unknown; positionUpdatedAts is elapsedRealtime) and "speeds" float[] —
    // an older helper omits them and the app must read them defensively. null when they cannot be read.
    // Build 71: on this phone the shell lacks MEDIA_CONTENT_CONTROL, so getActiveSessions(null) throws
    // SecurityException; the helper then reads the same sessions from `dumpsys media_session` instead.
    Bundle mediaSessions() = 55;
    // Build 64: asks packageName's media session to play what query finds (MediaController playFromSearch), with no
    // screen. 0=sent, 1=that app has no session, 2=no helper (the app alone cannot reach other apps' sessions), 3=error.
    int mediaPlayFromSearch(String packageName, String query) = 56;

    // Build 65: the link's rescue copy (identity, pairing, SDK token) kept by the helper as shell, outside the app's data,
    // so it outlives uninstalling the app: one file per package (build 66) under /data/local/tmp, readable by shell only. save: false when
    // too big or not written; load: null (or empty from an older helper) when there is none; clear: false when it stays.
    boolean saveLinkRescue(in byte[] data) = 57;
    byte[] loadLinkRescue() = 58;
    boolean clearLinkRescue() = 59;

    // Build 66: the copy of the app's adb key and wireless-paired flag (AdbKeyCopy bytes), kept by the helper next to the
    // rescue copy so a reinstall adopted by the helper imports the key adbd already trusts (no "Allow USB debugging?").
    // Same rules: one shell-only file per package (dir 0700, file 0600), atomic, size cap. save: false when too big or not
    // written; load: null when there is none; clear: false when it stays.
    boolean saveAdbKeyCopy(in byte[] data) = 60;
    byte[] loadAdbKeyCopy() = 61;
    boolean clearAdbKeyCopy() = 62;

    // Build 68 (review A, item 5): one line on what the helper's last app opening did (background tasks closed or moved on
    // the owner's screen, which way another copy opened), so the app can put it in the link's log. null when there is none
    // (or an older helper).
    String lastStartNote() = 63;
    // Build 68 (review A item 6, review B item 10): whether the helper's screen displayId came out trusted: 1 = yes,
    // 0 = no (made without the trusted flags because the shell lacks ADD_TRUSTED_DISPLAY), -1 = not the helper's screen.
    int displayTrusted(int displayId) = 64;

    // Build 74 (phone.close_app): closes [packageName]'s tasks in [userId] (-1 = the app's own user) on the helper's or an
    // adopted screen [displayId] only, like swiping them away in recents; tasks of it on any other screen (the owner's main
    // screen included) are never touched. "closed" int = tasks removed, "failed" int = tasks that would not close,
    // "elsewhere" int = tasks of the same copy on other screens (left alone), "mainTasks" int = of those, on the main
    // screen. null when displayId is not one of the helper's screens.
    Bundle closeAppOnDisplay(int displayId, String packageName, int userId) = 65;
    // Build 74: whether [packageName] in [userId] (-1 = the app's own user) plays audio now: 1 yes, 0 no, -1 unknown.
    int appPlaying(String packageName, int userId) = 66;
    // Build 74: `am force-stop` of [packageName] in [userId] (-1 = the app's own user) only, never of the app itself, the
    // helper's own package or a system app, and never while that copy has a task on the main screen.
    // 0 = stopped, 1 = refused: it has a task on the main screen, 2 = refused: not an app the agent may stop, 3 = error.
    int forceStopApp(String packageName, int userId) = 67;

    // Build 78 (owner, 15/12): startAppOnMain for another copy of the app (dual apps, e.g. user 999): the owner's
    // screen must be able to show the copy the agent uses (the second Muse), not only the normal version. Same
    // codes as startAppOnMain, plus 8=user not usable for copies, 13=needs the helper. An older helper has no
    // such method and the call answers with an error instead of opening the wrong version. (65 was already
    // closeAppOnDisplay from build 74; this is 68, append-only.)
    int startAppOnMainInUser(String packageName, int userId) = 68;

    // 沿用早先定下的销毁事务号;AIDL 要求要么全部方法编号要么都不编号
    void destroy() = 16777114;
}
