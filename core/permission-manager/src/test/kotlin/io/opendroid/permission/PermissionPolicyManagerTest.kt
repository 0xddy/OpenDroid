package io.opendroid.permission

import io.opendroid.engine.api.InstanceId
import io.opendroid.engine.api.RunId
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PermissionPolicyManagerTest {

    @Test
    fun rootGrantsNormalizeSignatureCaseAndRespectOnceAndRunInvalidation() {
        val mgr = PermissionPolicyManager()
        val id = InstanceId("inst-1")
        val run1 = RunId("run-1")
        val run2 = RunId("run-2")

        // Disabled by default
        assertFalse(mgr.isContainerRootEnabled(id))
        mgr.grantRoot(
            RootGrantRecord(
                instanceId = id.value,
                runId = run1.value,
                packageName = "io.opendroid.probe",
                signatureSha256 = "AA:BB:CC",
                containerUid = 10100,
                scope = RootGrantScope.THIS_RUN,
                grantedAtMs = 1L,
            ),
        )
        assertFalse(mgr.verifyRootAccess(id, run1, "io.opendroid.probe", "aa:bb:cc", 10100))

        // Enable -> grant with uppercase, verify with lowercase, revoke with mixed case
        mgr.setContainerRootEnabled(id, true)
        mgr.grantRoot(
            RootGrantRecord(
                instanceId = id.value,
                runId = run1.value,
                packageName = "io.opendroid.probe",
                signatureSha256 = "AA:BB:CC",
                containerUid = 10100,
                scope = RootGrantScope.THIS_RUN,
                grantedAtMs = 1L,
            ),
        )
        assertTrue(mgr.verifyRootAccess(id, run1, "io.opendroid.probe", "aa:bb:cc", 10100))
        // Different runId rejected
        assertFalse(mgr.verifyRootAccess(id, run2, "io.opendroid.probe", "aa:bb:cc", 10100))

        // Revoke with different case works
        mgr.revokeRootGrant(id, "io.opendroid.probe", "Aa:Bb:Cc", 10100)
        assertFalse(mgr.verifyRootAccess(id, run1, "io.opendroid.probe", "aa:bb:cc", 10100))

        // ONCE scope consumed after first verification
        mgr.grantRoot(
            RootGrantRecord(
                instanceId = id.value,
                runId = run1.value,
                packageName = "io.opendroid.probe",
                signatureSha256 = "DD:EE",
                containerUid = 10101,
                scope = RootGrantScope.ONCE,
                grantedAtMs = 2L,
            ),
        )
        assertTrue(mgr.verifyRootAccess(id, run1, "io.opendroid.probe", "dd:ee", 10101))
        assertFalse(mgr.verifyRootAccess(id, run1, "io.opendroid.probe", "dd:ee", 10101))
    }
}
