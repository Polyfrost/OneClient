package org.polyfrost.oneclient;

import java.lang.ref.SoftReference;
import java.net.http.HttpClient;
import java.time.Duration;

public final class Http {
    // an unreachable client stops its own threads, so a soft reference lets the garbage collector release them
    private static SoftReference<HttpClient> shared = new SoftReference<>(null);

    private Http() {
    }

    public static synchronized HttpClient client() {
        HttpClient client = shared.get();
        if (client == null) {
            client = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NORMAL)
                .connectTimeout(Duration.ofSeconds(10))
                .build();
            shared = new SoftReference<>(client);
        }
        return client;
    }
}
