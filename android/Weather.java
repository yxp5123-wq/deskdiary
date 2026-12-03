package app.deskdiary.android;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;

import javax.net.ssl.HttpsURLConnection;

final class Weather {
    private static final long MAX_AGE_MILLIS = 2 * 60 * 60 * 1000;
    private static final long FORECAST_INTERVAL_MILLIS = 15 * 60 * 1000;
    private static final String URL = "https://api.open-meteo.com/v1/forecast";
    private final ZoneId zone;

    final String payload;
    final ZonedDateTime measuredAt;
    final String temperature;
    final int code;
    final boolean night;
    private final LocalDate forecastDate;
    private final String low;
    private final String high;

    Weather(String payload) throws JSONException {
        this.payload = payload;
        JSONObject root = new JSONObject(payload);
        JSONObject current = root.getJSONObject("current");
        zone = ZoneId.of(root.optString("timezone", ZoneId.systemDefault().getId()));
        measuredAt = LocalDateTime.parse(current.getString("time")).atZone(zone);
        temperature = degrees(current.getDouble("temperature_2m"));
        code = current.getInt("weather_code");
        night = current.getInt("is_day") == 0;

        JSONObject daily = root.getJSONObject("daily");
        forecastDate = LocalDate.parse(daily.getJSONArray("time").getString(0));
        low = degrees(daily.getJSONArray("temperature_2m_min").getDouble(0));
        high = degrees(daily.getJSONArray("temperature_2m_max").getDouble(0));
    }

    static Weather fetch(String coordinates) throws IOException, JSONException {
        String[] pair = coordinates.split(",", 2);
        URL url = new URL(URL + "?latitude=" + pair[0] + "&longitude=" + pair[1]
                + "&timezone=auto&forecast_days=1&current=temperature_2m,weather_code,is_day"
                + "&daily=temperature_2m_min,temperature_2m_max");
        HttpsURLConnection connection = (HttpsURLConnection) url.openConnection();
        connection.setConnectTimeout(5000);
        connection.setReadTimeout(6000);
        connection.setInstanceFollowRedirects(false);
        try {
            int status = connection.getResponseCode();
            if (status != 200) {
                throw new IOException("Weather HTTP " + status);
            }
            try (InputStream input = connection.getInputStream()) {
                return new Weather(read(input));
            }
        } finally {
            connection.disconnect();
        }
    }

    private static String read(InputStream input) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] buffer = new byte[4096];
        int count;
        while ((count = input.read(buffer)) != -1) {
            if (output.size() + count > 65536) {
                throw new IOException("Unexpected weather response size");
            }
            output.write(buffer, 0, count);
        }
        return new String(output.toByteArray(), StandardCharsets.UTF_8);
    }

    boolean isFresh(Instant now) {
        long age = now.toEpochMilli() - measuredAt.toInstant().toEpochMilli();
        return age >= -FORECAST_INTERVAL_MILLIS && age <= MAX_AGE_MILLIS;
    }

    String todayRange(Instant now) {
        if (!forecastDate.equals(now.atZone(zone).toLocalDate())) {
            return "今日高低温待更新";
        }
        return "今日  " + low + " 至 " + high;
    }

    private static String degrees(double temperature) throws JSONException {
        if (!Double.isFinite(temperature)) {
            throw new JSONException("Invalid temperature");
        }
        return Long.toString(Math.round(temperature)).replace('-', '−') + "°";
    }

    static int icon(int code) {
        if (code < 0) return -1;
        if (code == 0) return 0;
        if (code < 3) return 1;
        if (code == 3) return 2;
        if (code == 45 || code == 48) return 3;
        if ((code >= 71 && code <= 77) || code == 85 || code == 86) return 5;
        if (code >= 95) return 6;
        return 4;
    }

    String description() {
        switch (icon(code)) {
            case 0: return "晴";
            case 1: return "多云";
            case 2: return "阴";
            case 3: return "雾";
            case 4: return "雨";
            case 5: return "雪";
            case 6: return "雷阵雨";
            default: return "天气待更新";
        }
    }
}
