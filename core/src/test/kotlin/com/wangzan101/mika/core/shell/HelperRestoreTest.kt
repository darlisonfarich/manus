package com.wangzan101.mika.core.shell

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HelperRestoreTest {
    private val mika = PermissionCommands.accessibilityService("com.wangzan101.mika")
    private val other = "com.example.reader/.ReaderService"
    private val yes = RestoreWish(revive = true, accessibility = true)

    @Test
    fun wishFollowsCapsuleModeTasksAndAccessibility() {
        assertTrue(RestoreWish.of(capsuleAlways = true, taskRunning = false, accessibilityWanted = true, accessibilityOn = false).revive)
        assertTrue(RestoreWish.of(capsuleAlways = false, taskRunning = true, accessibilityWanted = true, accessibilityOn = false).revive)
        // 无障碍还开着:异常死亡后也要回来并恢复授权,不能只在常驻胶囊或有任务时才修
        val accessibility = RestoreWish.of(capsuleAlways = false, taskRunning = false, accessibilityWanted = true, accessibilityOn = true)
        assertTrue(accessibility.revive)
        assertTrue(accessibility.accessibility)
        assertEquals(RestoreWish.NONE, RestoreWish.of(capsuleAlways = false, taskRunning = false, accessibilityWanted = true, accessibilityOn = false))
        // Build 85: link ligado e pareado, sozinho, já pede ressurreição (bit LINK=4).
        val linkOnly = RestoreWish.of(capsuleAlways = false, taskRunning = false, accessibilityWanted = false, accessibilityOn = false, linkWanted = true)
        assertTrue(linkOnly.revive)
        assertTrue(linkOnly.link)
        assertEquals(5, linkOnly.flags)
        assertEquals(linkOnly, RestoreWish.fromFlags(linkOnly.flags))
        assertEquals(RestoreWish.NONE, RestoreWish.of(capsuleAlways = false, taskRunning = false, accessibilityWanted = false, accessibilityOn = false, userExited = true, linkWanted = true))
    }

    @Test
    fun explicitExitSuppressesEveryRestorePath() {
        for (input in listOf(
            RestoreWish.of(capsuleAlways = true, taskRunning = false, accessibilityWanted = true, accessibilityOn = true, userExited = true),
            RestoreWish.of(capsuleAlways = false, taskRunning = true, accessibilityWanted = true, accessibilityOn = true, userExited = true),
            RestoreWish.of(capsuleAlways = false, taskRunning = false, accessibilityWanted = true, accessibilityOn = true, userExited = true),
        )) assertEquals(RestoreWish.NONE, input)
    }

    @Test
    fun accessibilityOnlyWhenWantedAndOn() {
        assertTrue(RestoreWish.of(true, false, accessibilityWanted = true, accessibilityOn = true).accessibility)
        // 用户在 Mika 里关掉了替我打开无障碍
        assertFalse(RestoreWish.of(true, false, accessibilityWanted = false, accessibilityOn = true).accessibility)
        // 用户趁 Mika 活着在系统设置里关掉了
        assertFalse(RestoreWish.of(true, false, accessibilityWanted = true, accessibilityOn = false).accessibility)
    }

    @Test
    fun flagsRoundTrip() {
        for (w in listOf(RestoreWish.NONE, yes, RestoreWish(true, false), RestoreWish(false, true))) {
            assertEquals(w, RestoreWish.fromFlags(w.flags))
        }
        assertEquals(0, RestoreWish.NONE.flags)
        assertEquals(RestoreWish.REVIVE or RestoreWish.ACCESSIBILITY, yes.flags)
    }

    @Test
    fun senderSendsOnNewShellOrChangedWish() {
        val sent = mutableListOf<Pair<String, RestoreWish>>()
        val sender = RestoreWishSender<String> { s, w -> sent += s to w; true }
        val a = "helper-a"
        sender.update(null, yes)
        assertTrue("没有助手就不交", sent.isEmpty())
        sender.update(a, yes)
        sender.update(a, yes)
        assertEquals(listOf(a to yes), sent)
        sender.update(a, RestoreWish.NONE)
        assertEquals(a to RestoreWish.NONE, sent.last())
        // 助手换了一个(新的 Binder):再交一次,哪怕心愿没变
        val b = String(charArrayOf('h'))
        sender.update(b, RestoreWish.NONE)
        assertEquals(3, sent.size)
        // 助手没了又回来:再交
        sender.update(null, RestoreWish.NONE)
        sender.update(b, RestoreWish.NONE)
        assertEquals(4, sent.size)
    }

    @Test
    fun senderRetriesAfterFailure() {
        var ok = false
        var calls = 0
        val sender = RestoreWishSender<String> { _, _ -> calls++; ok }
        sender.update("h", yes)
        ok = true
        sender.update("h", yes)
        sender.update("h", yes)
        assertEquals("失败的不算交过,下次再交;交到了就不重复", 2, calls)
    }

    @Test
    fun policyDoesNotRestoreForceStopButRecoversAfterManualLaunch() {
        val p = HelperRestorePolicy()
        assertEquals(HelperRestorePolicy.Decision.ForceStopped, p.decide(yes, appBack = false, now = 1_000, forceStopped = true))
        assertTrue("强停不消耗异常恢复次数", p.report(1_000).empty)
        // 手动打开会由系统清掉 stopped 标记;之后再次发生异常死亡,正常恢复仍然可用
        assertEquals(HelperRestorePolicy.Decision.Restore, p.decide(yes, appBack = false, now = 2_000, forceStopped = false))
    }

    @Test
    fun policyRestoresOnlyWhenWantedAndAppNotBack() {
        val p = HelperRestorePolicy()
        assertEquals(HelperRestorePolicy.Decision.NotWanted, p.decide(RestoreWish.NONE, appBack = false, now = 1_000))
        assertEquals(HelperRestorePolicy.Decision.AppBack, p.decide(yes, appBack = true, now = 1_000))
        assertTrue("没拉过", p.report(1_000).empty)
        assertEquals(HelperRestorePolicy.Decision.Restore, p.decide(yes, appBack = false, now = 2_000))
        assertEquals(HelperRestoreReport(2_000, 1, 0), p.report(2_000))
    }

    @Test
    fun policyBacksOffWithinWindowThenAllowsAgain() {
        val p = HelperRestorePolicy(maxAttempts = 3, windowMs = 600_000)
        repeat(3) { assertEquals(HelperRestorePolicy.Decision.Restore, p.decide(yes, false, now = 10_000L + it * 30_000)) }
        // 拉起来又马上死:窗口内第四次不拉
        assertEquals(HelperRestorePolicy.Decision.BackedOff, p.decide(yes, false, now = 100_000))
        assertEquals(HelperRestoreReport(70_000, 3, 100_000), p.report(100_000))
        // 第一次滑出窗口后又能拉一次
        assertEquals(HelperRestorePolicy.Decision.Restore, p.decide(yes, false, now = 610_000))
        assertEquals(3, p.report(610_000).recent)
        assertEquals(0, p.report(10 * 600_000L).recent)
    }

    @Test
    fun persistedWishExpiresAndDiesWithTheInstall() {
        val now = 10_000_000_000L
        assertTrue(HelperRestorePolicy.persistedWishValid(now - 1000, now, 42, 111, 42, 111))
        assertFalse("velho", HelperRestorePolicy.persistedWishValid(
            now - HelperRestorePolicy.WISH_TTL_MS - 1, now, 42, 111, 42, 111))
        assertFalse("reinstalação (firstInstall novo)", HelperRestorePolicy.persistedWishValid(now - 1000, now, 42, 111, 42, 222))
        assertFalse("uid novo", HelperRestorePolicy.persistedWishValid(now - 1000, now, 42, 111, 43, 111))
        assertFalse("formato antigo sem savedAt", HelperRestorePolicy.persistedWishValid(0, now, 0, 0, 42, 111))
        assertTrue("relógio p/ trás não apaga permanente", HelperRestorePolicy.persistedWishValid(now + 1000, now, 42, 111, 42, 111))
        assertFalse("baseline salvo 0 inválido", HelperRestorePolicy.persistedWishValid(now - 1000, now, 0, 111, 42, 111))
        assertFalse("baseline atual 0 inválido", HelperRestorePolicy.persistedWishValid(now - 1000, now, 42, 111, 42, 0))
    }

    @Test
    fun legacyMigrationOnlyExactParseableAndSavedAtRules() {
        assertTrue(HelperRestorePolicy.legacyWishParseable(listOf("5", "1,2", "3", "0")))
        assertTrue(HelperRestorePolicy.legacyWishParseable(listOf("0", "", "0", "0")))
        for (bad in listOf(
            listOf("5", "1,2", "3"),                       // truncado
            listOf("5", "1,2", "3", "0", "extra"),         // linhas a mais
            listOf("8", "", "0", "0"), listOf("-1", "", "0", "0"), listOf("x", "", "0", "0"),
            listOf("5", "1,x", "0", "0"), listOf("5", "-1", "0", "0"),
            listOf("5", "", "-1", "0"), listOf("5", "", "0", "x"), listOf("", "", "", ""),
        )) assertFalse("não migra: $bad", HelperRestorePolicy.legacyWishParseable(bad))
        assertTrue(HelperRestorePolicy.currentWishParseable(listOf("5","","0","0","100","42","111")))
        assertFalse(HelperRestorePolicy.currentWishParseable(listOf("5","","0","0","0","42","111")))
        assertFalse(HelperRestorePolicy.currentWishParseable(listOf("5","","0","0","100","42")))
        // savedAt: reafirmação renova, persist de attempts não; deferred bloqueia.
        assertEquals(200L, HelperRestorePolicy.nextSavedAtMs(100, 200, explicitReaffirm = true))
        assertEquals(100L, HelperRestorePolicy.nextSavedAtMs(100, 200, explicitReaffirm = false))
        assertEquals(200L, HelperRestorePolicy.nextSavedAtMs(0, 200, explicitReaffirm = false))
        assertFalse(HelperRestorePolicy.persistAllowed(loadDeferred = true))
        assertTrue(HelperRestorePolicy.persistAllowed(loadDeferred = false))
    }

    @Test
    fun round5DeferredWishLoadsBeforeReaffirmAndLoadFailureDefers() {
        // 4: deferred -> load antes de aplicar next (attempts preservados pelo adopt).
        assertEquals(HelperRestorePolicy.WishApplyOrder.LOAD_THEN_APPLY,
            HelperRestorePolicy.wishApplyOrder(loadDeferred = true))
        assertEquals(HelperRestorePolicy.WishApplyOrder.APPLY,
            HelperRestorePolicy.wishApplyOrder(loadDeferred = false))
        // Simulação da ordem: adopt velho (attempts) depois next vence.
        val policy = HelperRestorePolicy(); policy.restore(HelperRestorePolicy.Snapshot(listOf(10L, 20L), 20L, 0L))
        var wish = RestoreWish.NONE
        val next = RestoreWish.fromFlags(5)
        wish = RestoreWish.fromFlags(1) // adopt do arquivo
        wish = next // reafirmação aplicada depois
        assertEquals(next, wish); assertEquals(listOf(10L, 20L), policy.snapshot().attempts)
        // Exceção marca deferred; arquivo ausente limpa; baseline ilegível adia.
        assertTrue(HelperRestorePolicy.deferredAfterLoad(true, loadThrew = true, baselineUnreadable = false))
        assertFalse(HelperRestorePolicy.deferredAfterLoad(false, loadThrew = true, baselineUnreadable = true))
        assertTrue(HelperRestorePolicy.deferredAfterLoad(true, loadThrew = false, baselineUnreadable = true))
        assertFalse(HelperRestorePolicy.deferredAfterLoad(true, loadThrew = false, baselineUnreadable = false))
    }

    @Test
    fun round6PendingExplicitWishWinsLateLoadAndNoneDoesNotResurrect() {
        val loaded = RestoreWish.fromFlags(7)
        // Explícito pendente reaplicado após load tardio; attempts adotados à parte.
        assertEquals(RestoreWish.fromFlags(5),
            HelperRestorePolicy.resolveWishAfterLoad(RestoreWish.fromFlags(5), loaded))
        assertEquals(RestoreWish.NONE,
            HelperRestorePolicy.resolveWishAfterLoad(RestoreWish.NONE, loaded))
        assertEquals(loaded, HelperRestorePolicy.resolveWishAfterLoad(null, loaded))
        // Poll/maybeRestore retenta deferred; sem wish conhecido não decide.
        assertTrue(HelperRestorePolicy.retryDeferredLoad(true))
        assertFalse(HelperRestorePolicy.retryDeferredLoad(false))
        assertFalse(HelperRestorePolicy.mayDecideRestore(true, null))
        assertFalse(HelperRestorePolicy.mayDecideRestore(true, RestoreWish.NONE)) // R7-2: pending não fura cap sem attempts adotados
        assertTrue(HelperRestorePolicy.mayDecideRestore(false, null))
    }

    @Test
    fun policyIgnoresClockGoingBack() {
        val p = HelperRestorePolicy(maxAttempts = 1, windowMs = 600_000)
        assertEquals(HelperRestorePolicy.Decision.Restore, p.decide(yes, false, now = 500_000))
        assertEquals(HelperRestorePolicy.Decision.Restore, p.decide(yes, false, now = 1_000))
    }

    @Test
    fun accessibilityCommandsAppendWithoutDuplicates() {
        assertEquals(
            listOf("settings put secure enabled_accessibility_services '$other:$mika'", "settings put secure accessibility_enabled 1"),
            RestoreCommands.accessibility(other, mika),
        )
        assertEquals(
            listOf("settings put secure enabled_accessibility_services '$mika'", "settings put secure accessibility_enabled 1"),
            RestoreCommands.accessibility("null", mika),
        )
        // 已经在列表里(哪种写法都算):不重写列表,只开总开关
        assertEquals(listOf(RestoreCommands.ENABLE_ACCESSIBILITY), RestoreCommands.accessibility("$mika:$other", mika))
        assertEquals(
            listOf(RestoreCommands.ENABLE_ACCESSIBILITY),
            RestoreCommands.accessibility("com.wangzan101.mika/com.wangzan101.mika.a11y.MikaAccessibilityService", mika),
        )
    }

    @Test
    fun startCheckClassifiesLoss() {
        val removed = A11yObservation(enabled = false, connected = false)
        val unbound = A11yObservation(enabled = true, connected = false)
        val fine = A11yObservation(enabled = true, connected = true)
        assertEquals(A11yLoss.Removed, A11yStartCheck.loss(removed, connectedSoon = false, expected = true))
        // 起来时被拿掉,随后修好了:照样记一次被拿掉
        assertEquals(A11yLoss.Removed, A11yStartCheck.loss(removed, connectedSoon = true, expected = true))
        assertEquals(A11yLoss.Unbound, A11yStartCheck.loss(unbound, connectedSoon = false, expected = true))
        assertNull("几秒内系统自己绑上了", A11yStartCheck.loss(unbound, connectedSoon = true, expected = true))
        assertNull(A11yStartCheck.loss(fine, connectedSoon = true, expected = true))
        assertNull("从没连上过(还没设置)不算", A11yStartCheck.loss(removed, connectedSoon = false, expected = false))
    }

    @Test fun round7PendingDeferredCapAndMergedAttempts() {
        // pending+deferred: não decide (attempts do arquivo desconhecidos).
        assertFalse(HelperRestorePolicy.mayDecideRestore(true, RestoreWish(revive = true, accessibility = false)))
        // Load tardio funde: 2 memória + 2 arquivo (1 duplicata) = 3 => cap 3/10min.
        val policy = HelperRestorePolicy()
        val wish = RestoreWish(revive = true, accessibility = false)
        assertEquals(HelperRestorePolicy.Decision.Restore, policy.decide(wish, false, 1_000))
        assertEquals(HelperRestorePolicy.Decision.Restore, policy.decide(wish, false, 2_000))
        policy.adoptMerged(HelperRestorePolicy.Snapshot(listOf(2_000, 3_000), 3_000, 0))
        assertEquals(listOf(1_000L, 2_000L, 3_000L), policy.snapshot().attempts)
        assertEquals(HelperRestorePolicy.Decision.BackedOff, policy.decide(wish, false, 4_000))
        // Janela passa: volta a poder (cap é por janela, não envenena).
        assertEquals(HelperRestorePolicy.Decision.Restore,
            policy.decide(wish, false, 1_000 + HelperRestorePolicy.WINDOW_MS + 3_000))
    }

    @org.junit.Test fun build88RevivalInvisibleFirstFlashLast() {
        org.junit.Assert.assertEquals(HelperRevivalPlan.Route.INVISIBLE_BROADCAST, HelperRevivalPlan.route(0))
        org.junit.Assert.assertEquals(HelperRevivalPlan.Route.INVISIBLE_BROADCAST, HelperRevivalPlan.route(1))
        org.junit.Assert.assertEquals(HelperRevivalPlan.Route.FLASH_LAST_RESORT, HelperRevivalPlan.route(2))
    }

}
