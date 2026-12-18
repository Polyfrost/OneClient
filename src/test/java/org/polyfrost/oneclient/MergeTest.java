package org.polyfrost.oneclient;

import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class MergeTest {
    private static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void identicalPartsAreKeptVerbatim() {
        byte[] part = bytes("{\"version\": 1}\n");
        assertEquals(new String(part), new String(BundleUpdater.merge(List.of(part, bytes("{\"version\": 1}\n")))));
    }

    @Test
    void earlierKeysWin() {
        byte[] merged = BundleUpdater.merge(List.of(
            bytes("{\"overrides\":{\"a\":{\"-depends\":{\"x\":\"*\"}}},\"version\":1}"),
            bytes("﻿{\"version\":2,\"overrides\":{\"a\":{\"-depends\":{\"y\":\"*\"}},\"b\":{}}}")));
        assertEquals(
            JsonParser.parseString("{\"version\":1,\"overrides\":{\"a\":{\"-depends\":{\"x\":\"*\",\"y\":\"*\"}},\"b\":{}}}"),
            JsonParser.parseString(new String(merged, StandardCharsets.UTF_8)));
        assertEquals("version", JsonParser.parseString(new String(merged, StandardCharsets.UTF_8)).getAsJsonObject().keySet().iterator().next());
    }
}
