package com.sentra.helper

/**
 * r54-b test helper: [Remediation.run] now returns a distinct [Remediation.PassResult]; a test that
 * expects a real pass unwraps it here, and a Skipped/Interrupted/Failed result fails loudly instead
 * of silently nulling.
 */
fun Remediation.PassResult.done(): Remediation.PassResult.Completed =
    this as? Remediation.PassResult.Completed ?: error("expected a completed pass, got $this")
