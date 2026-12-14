package com.sentra.helper

/**
 * INTERNAL fault-injection seam used exclusively by the JVM regression suite (P0-02).
 *
 * The auditor's evidence harness simulated OS failures by wrapping platform fakes; under the
 * Gradle unit-test runner the platform stubs cannot be replaced at the same depth, so the
 * helper carries a tiny, inert-by-default injection point instead: tests name the OPERATION
 * whose failure they want to simulate ("master-submit-accepted", "post-pass-policy-lookup"),
 * never a call COUNT, and [maybeFail] throws exactly once at that named operation.
 *
 * Production behavior is unchanged: [failPoint] is null, so [maybeFail] returns immediately.
 */
internal object PassFaults {

    /** Named operation that should fail once on its next encounter (null = no fault). */
    @Volatile
    var failPoint: String? = null

    /**
     * Throws [IllegalStateException] iff [failPoint] names this [point]; the fault is consumed
     * (fires exactly once) so the failing pass continues down its honest failure path.
     */
    fun maybeFail(point: String) {
        if (failPoint == point) {
            failPoint = null
            throw IllegalStateException("injected fault at '$point'")
        }
    }
}
