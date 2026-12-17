package org.polyfrost.oneclient;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.reflect.TypeToken;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

final class ProjectInfo {
    private static final Logger LOG = LoggerFactory.getLogger("BundleUpdater");
    private static final int IDS_PER_REQUEST = 100;

    record Info(String name, String description, String icon, List<String> authors) {
    }

    private ProjectInfo() {
    }

    static Map<String, Info> read(Path cache) {
        try {
            if (Files.exists(cache)) {
                Map<String, Info> map = new Gson().fromJson(Files.readString(cache), new TypeToken<TreeMap<String, Info>>() {}.getType());
                if (map != null) return map;
            }
        } catch (Exception e) {
            LOG.warn("Could not read {}", cache, e);
        }
        return new TreeMap<>();
    }

    static Map<String, Info> refresh(String api, List<String> ids, Map<String, Info> cached, Path cache) {
        if (ids.isEmpty()) return cached;
        try {
            Map<String, Info> next = new TreeMap<>(cached);
            for (int i = 0; i < ids.size(); i += IDS_PER_REQUEST) {
                List<String> batch = ids.subList(i, Math.min(ids.size(), i + IDS_PER_REQUEST));
                JsonArray projects = get(api, "/v2/projects", batch).getAsJsonArray();
                List<String> teams = new ArrayList<>();
                projects.forEach(p -> {
                    String team = string(p.getAsJsonObject(), "team");
                    if (team != null && !teams.contains(team)) teams.add(team);
                });
                Map<String, List<String>> members = members(api, teams);
                for (JsonElement element : projects) {
                    JsonObject p = element.getAsJsonObject();
                    next.put(p.get("id").getAsString(), new Info(string(p, "title"), string(p, "description"),
                        string(p, "icon_url"), members.getOrDefault(string(p, "team"), List.of())));
                }
            }
            BundleUpdater.writeJson(cache, next);
            return next;
        } catch (Exception e) {
            LOG.warn("Could not fetch Modrinth project info; keeping the cached copy", e);
            return cached;
        }
    }

    private static Map<String, List<String>> members(String api, List<String> teams) {
        Map<String, List<String>> byTeam = new HashMap<>();
        if (teams.isEmpty()) return byTeam;
        try {
            for (JsonElement team : get(api, "/v2/teams", teams).getAsJsonArray()) {
                List<String> names = new ArrayList<>();
                String id = null;
                for (JsonElement m : team.getAsJsonArray()) {
                    JsonObject member = m.getAsJsonObject();
                    id = string(member, "team_id");
                    String name = member.has("user") ? string(member.getAsJsonObject("user"), "username") : null;
                    if (name == null) continue;
                    if ("owner".equalsIgnoreCase(string(member, "role"))) names.add(0, name);
                    else names.add(name);
                }
                if (id != null) byTeam.put(id, List.copyOf(names));
            }
        } catch (Exception e) {
            LOG.warn("Could not fetch Modrinth project teams", e);
        }
        return byTeam;
    }

    private static JsonElement get(String api, String path, List<String> ids) throws Exception {
        JsonArray array = new JsonArray();
        ids.forEach(array::add);
        HttpRequest request = HttpRequest.newBuilder(URI.create(api + path + "?ids=" + URLEncoder.encode(array.toString(), StandardCharsets.UTF_8)))
            .timeout(Duration.ofSeconds(15))
            .header("User-Agent", BundleUpdater.USER_AGENT)
            .build();
        HttpResponse<String> response = BundleUpdater.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) throw new IllegalStateException("HTTP " + response.statusCode() + " from " + path);
        return JsonParser.parseString(response.body());
    }

    private static String string(JsonObject json, String member) {
        JsonElement e = json.get(member);
        if (e == null || !e.isJsonPrimitive()) return null;
        String value = e.getAsString().strip();
        return value.isEmpty() ? null : value;
    }
}
