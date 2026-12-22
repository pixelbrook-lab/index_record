package com.melonhu.indexrecord.logic

import com.melonhu.indexrecord.data.model.RawData
import com.melonhu.indexrecord.diagnostics.CaptureOutcome
import com.melonhu.indexrecord.diagnostics.DiagnosticNote
import com.melonhu.indexrecord.parser.ParseResult

/**
 * 解析结局到诊断口径的翻译。
 *
 * 空结果与失败必须分开：空结果是「解析器认得这个 URL，但一条都没取到」，
 * 通常意味着平台改了字段名；失败是「解析过程抛错」，通常意味着结构变了。
 * 两者在报告里指向不同的修改动作，混在一起就失去了诊断价值。
 */
internal fun ParsedCapture.diagnosticOutcome(): CaptureOutcome = when (result) {
    is ParseResult.Failure -> CaptureOutcome.FAILED
    is ParseResult.Ignored -> CaptureOutcome.IGNORED
    is ParseResult.Partial -> CaptureOutcome.PARTIAL
    is ParseResult.Success -> if (records.isEmpty()) CaptureOutcome.EMPTY else CaptureOutcome.PERSISTED
}

internal fun ParsedCapture.diagnosticNotes(): List<DiagnosticNote> =
    result.diagnostics.map { DiagnosticNote(it.stage, it.message) }

/** 诊断记录失败绝不能影响采集，所以整段吞异常。 */
internal fun RawData.recordDiagnostic(capture: ParsedCapture) {
    if (capture.policy is HostVisitPolicy && capture.result !is ParseResult.Failure) return
    runCatching {
        DiagnosticsRecorder.recordCapture(
            hostApp = hostApp,
            outcome = capture.diagnosticOutcome(),
            records = capture.records.size,
            notes = capture.diagnosticNotes(),
            sampleUrl = url
        )
    }
}
