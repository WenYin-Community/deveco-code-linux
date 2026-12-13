package org.deveco.code.session.model

import org.deveco.code.MyMessageBundle
import org.deveco.code.session.model.conversation.ConversationItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * CREDIT_EXHAUSTED_ERROR: the shared credit-marker regex that keeps the ASCII
 * contract marker out of the UI. Keep in sync with the TUI matcher in
 * packages/opencode/src/cli/deveco-ui/register.ts.
 */
class CreditExhaustedErrorTest {
    @Test
    fun `dedicated card recognizes localized system rows but not ordinary errors`() {
        val credit =
            ConversationItem.system("credit", "System", localizedCreditExhaustedError("insufficient_credit")!!)
        val ordinary = ConversationItem.system("error", "System", "Cannot connect to API")

        assertTrue(isCreditExhaustedItem(credit))
        assertFalse(isCreditExhaustedItem(ordinary))
        assertTrue(isCreditExhaustedError(credit.text))
        assertTrue(isCreditExhaustedError("任意云端原文", cloudType = true))
        assertTrue(isCreditExhaustedError("积分已耗尽，请充值后继续使用 (insufficient_credit)"))
        assertFalse(isCreditExhaustedError(ordinary.text))
        assertFalse(isCreditExhaustedItem(ConversationItem.agent("agent", credit.text)))
        assertEquals(MyMessageBundle.message("session.error.creditExhausted"), credit.text)
    }

    @Test
    fun `matches the contract marker inside a localized message`() {
        assertTrue(CREDIT_EXHAUSTED_ERROR.containsMatchIn("积分已耗尽，请充值后继续使用 (insufficient_credit)"))
    }

    @Test
    fun `localized fallback line remains a credit card without the ascii marker`() {
        val localized = MyMessageBundle.message("session.error.creditExhausted")

        assertEquals(localized, localizedCreditExhaustedError(localized))
        assertTrue(isCreditExhaustedItem(ConversationItem.system("credit", "System", localized)))
    }

    @Test
    fun `shared credit predicate covers every gateway credit type`() {
        assertTrue(isCreditFailureType("CreditInsufficient"))
        assertTrue(isCreditFailureType("CreditExhausted"))
        assertTrue(isCreditFailureType("CreditAccountNotFound"))
        assertTrue(isCreditFailureType("CreditAccountUnavailable"))
        assertTrue(isCreditFailureType("CreditServiceUnavailable"))
        assertFalse(isCreditFailureType(null))
        assertFalse(isCreditFailureType(""))
        assertFalse(isCreditFailureType("RateLimited"))
        assertFalse(isCreditFailureType("CreditInsufficientError"))
    }

    @Test
    fun `matches singular and plural exhausted spellings case-insensitively`() {
        assertTrue(CREDIT_EXHAUSTED_ERROR.containsMatchIn("credit exhausted"))
        assertTrue(CREDIT_EXHAUSTED_ERROR.containsMatchIn("Credits_Exhausted: balance too low"))
        assertTrue(CREDIT_EXHAUSTED_ERROR.containsMatchIn("CREDITS EXHAUSTED"))
        assertTrue(CREDIT_EXHAUSTED_ERROR.containsMatchIn("CreditExhausted"))
    }

    @Test
    fun `does not match other errors or marker-less wording`() {
        assertFalse(CREDIT_EXHAUSTED_ERROR.containsMatchIn("429 Too Many Requests"))
        assertFalse(CREDIT_EXHAUSTED_ERROR.containsMatchIn("Payment Required"))
        assertFalse(CREDIT_EXHAUSTED_ERROR.containsMatchIn("HUAWEI real-name verification required"))
        assertFalse(CREDIT_EXHAUSTED_ERROR.containsMatchIn("积分已耗尽，请充值后继续使用"))
    }
}
