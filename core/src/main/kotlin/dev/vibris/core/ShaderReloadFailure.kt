package dev.vibris.core

import dev.vibris.api.ReloadResult
import dev.vibris.protocol.v2.ArtifactMetadata
import dev.vibris.protocol.v2.ErrorCode
import java.io.IOException

internal object ShaderReloadFailure {
    // The same error can appear in the terminal, prelude and every action receipt.
    private const val SUMMARY_LIMIT = 4096

    fun create(reload: ReloadResult): RuntimeJobExecutor.Failure {
        val message = reload.diagnostics
            .firstOrNull { it.severity == ReloadResult.Severity.ERROR }
            ?.message
            ?: "Shader reload failed."
        val summary = if (message.length <= SUMMARY_LIMIT) message else {
            message.take(SUMMARY_LIMIT).dropLastWhile(Char::isHighSurrogate) + " [truncated]"
        }
        return RuntimeJobExecutor.Failure(
            ErrorCode.ERROR_CODE_SHADER_COMPILE_FAILED,
            summary,
            emptyList(),
            reload.diagnostics,
            null,
            false,
            emptyList(),
            emptyList(),
        )
    }

    fun artifacts(
        logs: ShaderLogSink,
        job: CoreJob,
        failure: RuntimeJobExecutor.Failure,
    ): List<ArtifactMetadata> {
        if (failure.code != ErrorCode.ERROR_CODE_SHADER_COMPILE_FAILED) return failure.artifacts
        // A screenshot transaction owns this same request directory until prepared.use has unwound.
        return try {
            failure.artifacts + logs.writeShaderLog(job.workspaceId, job.requestId, failure.diagnostics)
        } catch (_: IOException) {
            failure.artifacts
        }
    }
}
