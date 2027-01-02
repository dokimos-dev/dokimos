package dev.dokimos.examples.dataset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.dokimos.core.Dataset;
import dev.dokimos.core.DatasetResolutionException;
import java.io.IOException;
import org.junit.jupiter.api.Test;

class HttpDatasetExampleTest {

    @Test
    void demoServerServesTheBundledDatasetOverHttp() throws IOException {
        HttpDatasetExample.DemoServer demo = HttpDatasetExample.startDemoServer();
        String url = demo.url();
        assertThat(url).startsWith("http://localhost:").endsWith("/qa-dataset-v1.json");

        Dataset dataset = HttpDatasetResolver.builder().build().resolve(url);

        assertThat(dataset.name()).isEqualTo("QA Dataset");
        assertThat(dataset.size()).isEqualTo(2);
        assertThat(dataset.get(0).expectedOutput()).isEqualTo("Bern");

        // Closing the server takes the URL down with it.
        demo.close();
        assertThatThrownBy(() -> HttpDatasetResolver.builder().build().resolve(url))
                .isInstanceOf(DatasetResolutionException.class);
    }
}
