package com.helltar.vusan.agent

import com.helltar.vusan.i18n.Messages
import com.helltar.vusan.llm.LlmFailure

/** The canned reply a failed turn earns: a wait, a sign-in, a reworded request, or the generic one. */
internal fun Messages.failureReply(failure: LlmFailure?): String =
    when (failure) {
        LlmFailure.ContentRefused -> contentPolicyReply
        is LlmFailure.AllowanceSpent -> subscriptionLimitReply(failure.resetsIn)
        LlmFailure.SignInRequired -> signInRequiredReply
        LlmFailure.Overloaded -> overloadedReply
        LlmFailure.ModelNotInPlan, LlmFailure.ContextOverflow, LlmFailure.ServerError, LlmFailure.NoAnswer, LlmFailure.Unexplained, null ->
            fallbackErrorReply
    }
