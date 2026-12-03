package kr.co.synapseai.entrust.entrust

import android.content.Context
import com.google.android.play.core.integrity.IntegrityManagerFactory
import com.google.android.play.core.integrity.StandardIntegrityManager.PrepareIntegrityTokenRequest
import com.google.android.play.core.integrity.StandardIntegrityManager.StandardIntegrityTokenRequest

/** A missing project number leaves the optional service disabled. */
class PlayIntegrity(context: Context, private val cloudProject: Long?) {
    private val manager by lazy { IntegrityManagerFactory.createStandard(context.applicationContext) }

    fun request(requestHash: String, done: (Result<String?>) -> Unit) {
        val project = cloudProject ?: run { done(Result.success(null)); return }
        if (project <= 0 || !Regex("[A-Za-z0-9_-]{43}").matches(requestHash)) {
            done(Result.failure(IllegalArgumentException("Play Integrity configuration")))
            return
        }
        manager.prepareIntegrityToken(PrepareIntegrityTokenRequest.builder().setCloudProjectNumber(project).build())
            .addOnSuccessListener { provider ->
                provider.request(StandardIntegrityTokenRequest.builder().setRequestHash(requestHash).build())
                    .addOnSuccessListener { response -> done(Result.success(response.token())) }
                    .addOnFailureListener { error -> done(Result.failure(error)) }
            }
            .addOnFailureListener { error -> done(Result.failure(error)) }
    }
}
