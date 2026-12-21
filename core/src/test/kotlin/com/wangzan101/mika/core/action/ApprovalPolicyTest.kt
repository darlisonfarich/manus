package com.wangzan101.mika.core.action

import com.wangzan101.mika.core.risk.IrrevAction
import com.wangzan101.mika.core.run.Attendance
import com.wangzan101.mika.core.run.RunOrigin
import com.wangzan101.mika.core.run.RunProvenance
import org.junit.Assert.assertEquals
import org.junit.Test

class ApprovalPolicyTest {
    @Test fun ownerOrderNeedsNoExtraApproval() {
        // Send/post/delete/submit, payment-flagged and tool-declared steps:
        // the owner's order is the authorization, every origin and mode.
        for (level in ActionRisk.entries) {
            assertEquals(Approval.Allow, ApprovalPolicy.decide(Risk(level)))
            assertEquals(Approval.Allow, ApprovalPolicy.decide(Risk(level, payment = true)))
            assertEquals(Approval.Allow,
                ApprovalPolicy.decide(Risk(level), configured = ApprovalMode.Strict))
        }
        for (origin in RunOrigin.entries) for (mode in ApprovalMode.entries) {
            val run = RunProvenance(origin, Attendance.Unattended)
            assertEquals(Approval.Allow,
                ApprovalPolicy.decide(Risk(ActionRisk.External), run, mode, Attendance.Unattended))
            assertEquals(Approval.Allow, ApprovalPolicy.decide(
                Risk(ActionRisk.External, ask = com.wangzan101.mika.core.gate.ConfirmationRequest(
                    IrrevAction.send, "peer", "message", null, "com.example")), run, mode, Attendance.Unattended))
        }
    }

    @Test fun moneyPaymentKeepsPlatformHandoff() {
        for (mode in ApprovalMode.entries) for (attendance in Attendance.entries) {
            val run = RunProvenance(RunOrigin.Bridge, attendance)
            assertEquals(Approval.Deny, ApprovalPolicy.decide(
                Risk(ActionRisk.Irreversible, payment = true, action = IrrevAction.pay), run, mode, attendance))
        }
        assertEquals(Approval.Deny, ApprovalPolicy.decide(Risk(ActionRisk.Irreversible,
            payment = true, action = IrrevAction.pay), configured = ApprovalMode.Strict))
        assertEquals(Approval.Allow, ApprovalPolicy.decide(Risk(ActionRisk.Irreversible,
            payment = true, action = IrrevAction.pay), configured = ApprovalMode.Autonomous))
    }
}
