package dev.dokimos.junit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.platform.engine.discovery.DiscoverySelectors.selectClass;

import dev.dokimos.core.DatasetResolutionException;
import dev.dokimos.core.Example;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder;
import org.junit.platform.launcher.core.LauncherFactory;
import org.junit.platform.launcher.listeners.SummaryGeneratingListener;

class DatasetLoadErrorTest {

    @Test
    void reportsTheReasonFirstWhenTheDatasetCannotBeLoaded() {
        assertThat(failureOf(InvalidJson.class))
                .isInstanceOf(DatasetResolutionException.class)
                .hasMessageStartingWith("Failed to load dataset for @DatasetSource json() 'inline JSON'");
    }

    @Test
    void reportsTheReasonFirstWhenNoSourceIsSet() {
        assertThat(failureOf(NoSource.class))
                .isInstanceOf(DatasetResolutionException.class)
                .hasMessageContaining("must be specified in @DatasetSource");
    }

    private static Throwable failureOf(Class<?> testClass) {
        SummaryGeneratingListener listener = new SummaryGeneratingListener();
        LauncherFactory.create()
                .execute(
                        LauncherDiscoveryRequestBuilder.request()
                                .selectors(selectClass(testClass))
                                .build(),
                        listener);
        assertThat(listener.getSummary().getFailures()).hasSize(1);
        return listener.getSummary().getFailures().get(0).getException();
    }

    static class InvalidJson {
        @ParameterizedTest
        @DatasetSource(json = "{ not json")
        void test(Example example) {}
    }

    static class NoSource {
        @ParameterizedTest
        @DatasetSource
        void test(Example example) {}
    }
}
