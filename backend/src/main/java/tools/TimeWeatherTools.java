package tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Locale;

/**
 * 生活类工具：时间查询、天气查询
 *
 * 时间查询走本地时钟，不联网；
 * 天气查询使用 Open-Meteo 的免费接口（无需 API Key），需要联网。
 */
@Component
public class TimeWeatherTools {

    private static final DateTimeFormatter TIME_FORMAT =
            DateTimeFormatter.ofPattern("yyyy年M月d日 EEEE HH:mm:ss", Locale.CHINA);

    private final ObjectMapper objectMapper = new ObjectMapper();

    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(8))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();

    /**
     * 查询当前日期和时间
     *
     * @param timeZone 可选时区，如 Asia/Shanghai；为空时使用服务器所在时区
     */
    @Tool(description = "查询当前的日期和时间，用于回答“现在几点”“今天星期几”“今天几号”这类问题")
    public String getCurrentTime(
            @ToolParam(description = "时区名称，例如 Asia/Shanghai、Asia/Tokyo；不知道就传空字符串，表示使用本地时区",
                    required = false) String timeZone
    ) {
        ZoneId zone = ZoneId.systemDefault();
        if (timeZone != null && !timeZone.isBlank()) {
            try {
                zone = ZoneId.of(timeZone.trim());
            } catch (Exception ignored) {
                // 时区写错时退回服务器默认时区
            }
        }
        ZonedDateTime now = ZonedDateTime.now(zone);
        return "现在是 " + now.format(TIME_FORMAT) + "（时区：" + zone + "）";
    }

    /**
     * 查询城市当前天气
     *
     * @param city 城市名称，如 北京、上海、杭州
     */
    @Tool(description = "查询指定城市当前的天气情况，会返回天气状况、气温、体感温度、湿度和风速。需要联网")
    public String getWeather(
            @ToolParam(description = "城市名称，例如 北京、上海、杭州、广州") String city
    ) {
        if (city == null || city.isBlank()) {
            return "错误：请告诉我城市名称。";
        }
        try {
            // 第一步：城市名 -> 经纬度
            String geoUrl = "https://geocoding-api.open-meteo.com/v1/search?name="
                    + URLEncoder.encode(city.trim(), StandardCharsets.UTF_8)
                    + "&count=1&language=zh&format=json";
            JsonNode results = getJson(geoUrl).path("results");
            if (!results.isArray() || results.isEmpty()) {
                return "没有找到城市「" + city + "」，可以换个更常见的写法试试。";
            }
            JsonNode place = results.get(0);
            double latitude = place.path("latitude").asDouble();
            double longitude = place.path("longitude").asDouble();
            String name = place.path("name").asText(city);
            String admin = place.path("admin1").asText("");
            String country = place.path("country").asText("");

            // 第二步：经纬度 -> 实时天气
            String weatherUrl = "https://api.open-meteo.com/v1/forecast?latitude=" + latitude
                    + "&longitude=" + longitude
                    + "&current=temperature_2m,relative_humidity_2m,apparent_temperature,weather_code,wind_speed_10m"
                    + "&timezone=auto";
            JsonNode current = getJson(weatherUrl).path("current");
            if (current.isMissingNode()) {
                return "暂时拿不到「" + name + "」的天气数据。";
            }

            int code = current.path("weather_code").asInt();
            String time = current.path("time").asText("").replace('T', ' ');

            StringBuilder text = new StringBuilder();
            text.append(name);
            if (!admin.isBlank() && !admin.equals(name)) {
                text.append("（").append(admin).append("）");
            }
            if (!country.isBlank()) {
                text.append("·").append(country);
            }
            text.append(" 当前天气：").append(weatherText(code)).append("\n")
                    .append("- 气温：").append(format(current.path("temperature_2m").asDouble()))
                    .append("℃（体感 ").append(format(current.path("apparent_temperature").asDouble())).append("℃）\n")
                    .append("- 湿度：").append(current.path("relative_humidity_2m").asInt()).append("%\n")
                    .append("- 风速：").append(format(current.path("wind_speed_10m").asDouble())).append(" km/h\n")
                    .append("- 数据时间：").append(time);
            return text.toString();
        } catch (Exception e) {
            return "查询天气失败（可能是网络问题）：" + e.getMessage();
        }
    }

    /** 发起 GET 请求并解析 JSON */
    private JsonNode getJson(String url) throws Exception {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(10))
                .header("User-Agent", "ai-pet-demo/1.0")
                .GET()
                .build();
        HttpResponse<String> response = httpClient.send(request,
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (response.statusCode() != 200) {
            throw new IllegalStateException("HTTP " + response.statusCode());
        }
        return objectMapper.readTree(response.body());
    }

    /** WMO 天气代码转中文 */
    private String weatherText(int code) {
        return switch (code) {
            case 0 -> "晴";
            case 1 -> "大致晴朗";
            case 2 -> "局部多云";
            case 3 -> "阴";
            case 45, 48 -> "有雾";
            case 51, 53, 55 -> "毛毛雨";
            case 56, 57 -> "冻毛毛雨";
            case 61 -> "小雨";
            case 63 -> "中雨";
            case 65 -> "大雨";
            case 66, 67 -> "冻雨";
            case 71 -> "小雪";
            case 73 -> "中雪";
            case 75 -> "大雪";
            case 77 -> "米雪";
            case 80, 81, 82 -> "阵雨";
            case 85, 86 -> "阵雪";
            case 95 -> "雷阵雨";
            case 96, 99 -> "雷阵雨伴冰雹";
            default -> "未知天气";
        };
    }

    private String format(double value) {
        return String.format(Locale.CHINA, "%.1f", value);
    }
}
