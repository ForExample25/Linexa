package com.fem.linexa.ui.screens.install;

import com.fem.linexa.service.installer.InstallCoordinator;
import com.fem.linexa.service.installer.InstallSelection;
import com.fem.linexa.service.installer.PrepareOutcome;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.mockito.Mockito;

/**
 * Stubs {@link InstallCoordinator#prepare} for the JVM wizard-transition test.
 *
 * <p>Mockito's argument matchers return null. Kotlin inserts a null check when
 * such a value is passed to a non-null Kotlin parameter, so stubbing a
 * multi-argument Kotlin method from Kotlin itself needs a Java seam. This
 * helper keeps that workaround in one place instead of weakening the
 * production signature or dropping the transition coverage.
 */
public final class InstallCoordinatorTestStubs {

    private InstallCoordinatorTestStubs() {
    }

    public static void stubPrepare(
            InstallCoordinator coordinator,
            AtomicInteger prepareCalls,
            AtomicReference<String> activeFlowId) {
        Mockito.when(coordinator.prepare(
                        Mockito.any(InstallSelection.class),
                        Mockito.anyString()))
                .thenAnswer(invocation -> {
                    int call = prepareCalls.incrementAndGet();
                    String flowId = "flow-" + (call + 1);
                    activeFlowId.set(flowId);
                    return new PrepareOutcome.Started(flowId);
                });
    }
}
