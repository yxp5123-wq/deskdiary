package app.deskdiary.android;

import android.content.Context;
import android.content.SharedPreferences;

import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URISyntaxException;

final class BackendSettings {
    private static final String PREFERENCES = "backends";
    final String model;
    final String monitor;
    final String token;
    final String weather;

    BackendSettings(String model, String monitor, String token, String weather) {
        this.model = base(model);
        this.monitor = base(monitor);
        this.token = token.trim();
        if (!this.token.matches("[!-~]*")) throw new IllegalArgumentException("访问令牌须为单行字符");
        this.weather = coordinates(weather);
    }

    static BackendSettings read(Context context) {
        SharedPreferences prefs = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE);
        return new BackendSettings(prefs.getString("model", ""), prefs.getString("monitor", ""),
                prefs.getString("token", ""), prefs.getString("weather", ""));
    }

    static boolean save(Context context, BackendSettings settings) {
        return context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).edit()
                .putString("model", settings.model).putString("monitor", settings.monitor)
                .putString("token", settings.token).putString("weather", settings.weather).commit();
    }

    static String base(String value) {
        String input = value.trim();
        if (input.isEmpty()) return "";
        try {
            URI uri = new URI(input);
            if (("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()))
                    && uri.getHost() != null && uri.getUserInfo() == null && uri.getRawQuery() == null
                    && uri.getRawFragment() == null && uri.getPort() <= 65535 && uri.getPort() != 0) {
                String root = uri.toASCIIString().replaceFirst("/+$", "");
                if (uri.getPath().replaceFirst("/+$", "").endsWith("/v1")) {
                    root = root.substring(0, root.length() - 3);
                }
                return root + "/";
            }
        } catch (URISyntaxException invalid) {
            throw new IllegalArgumentException("请填写完整的 HTTP 或 HTTPS 后台地址");
        }
        throw new IllegalArgumentException("请填写完整的 HTTP 或 HTTPS 后台地址");
    }

    private static String coordinates(String raw) {
        String value = raw.trim();
        if (value.isEmpty()) return "";
        String[] parts = value.replace('，', ',').split(",", -1);
        if (parts.length == 2) {
            try {
                double lat = Double.parseDouble(parts[0].trim());
                double lon = Double.parseDouble(parts[1].trim());
                if (Math.abs(lat) <= 90 && Math.abs(lon) <= 180) return lat + "," + lon;
            } catch (NumberFormatException ignored) { }
        }
        throw new IllegalArgumentException("天气坐标请填写纬度和经度，用逗号隔开");
    }

    static void authorize(HttpURLConnection connection, String token) {
        if (!token.isEmpty()) connection.setRequestProperty("Authorization", "Bearer " + token);
    }
}
