package me.trae.foundation.discord.webhook;

import me.trae.foundation.discord.webhook.data.DiscordAuthor;
import me.trae.foundation.discord.webhook.data.DiscordField;
import me.trae.foundation.discord.webhook.data.DiscordFooter;
import me.trae.foundation.utilities.UtilJson;
import org.junit.jupiter.api.Test;

import java.awt.Color;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class DiscordWebhookJsonTest {

    private static final String WEBHOOK_URL = "https://example.com/webhook";

    @Test
    void preservesMapKeyOrderForAllPayloadTypes() {
        assertEquals(List.of("content", "embeds"), List.copyOf(new DiscordWebhook(WEBHOOK_URL, "Ready").toJsonMap().keySet()));
        assertEquals(List.of("title", "description", "url", "color", "timestamp", "author", "footer", "fields"), List.copyOf(new DiscordEmbed().toJsonMap().keySet()));
        assertEquals(List.of("name", "url", "icon_url"), List.copyOf(new DiscordAuthor().toJsonMap().keySet()));
        assertEquals(List.of("text", "icon_url"), List.copyOf(new DiscordFooter().toJsonMap().keySet()));
        assertEquals(List.of("name", "value", "inline"), List.copyOf(new DiscordField().toJsonMap().keySet()));
    }

    @Test
    void nullPropertiesAndEmptyListsRemainInMapsButAreOmittedFromJson() {
        final DiscordEmbed embed = new DiscordEmbed();

        embed.setTimestamp(null);

        final Map<String, Object> embedMap = embed.toJsonMap();
        final Map<String, Object> webhookMap = new DiscordWebhook(WEBHOOK_URL, (String) null).toJsonMap();

        assertTrue(embed.getFields().isEmpty());
        assertNullEntries(embedMap, "title", "description", "url", "color", "timestamp", "author", "footer", "fields");
        assertNullEntries(webhookMap, "content", "embeds");
        assertEquals("{}", UtilJson.toJson(embedMap));
        assertEquals("{}", UtilJson.toJson(webhookMap));
    }

    @Test
    void webhookConstructorsCreateTextAndEmbedPayloadsWithoutTheDestinationUrl() {
        final DiscordEmbed firstEmbed = new DiscordEmbed("First");
        final DiscordEmbed secondEmbed = new DiscordEmbed("Second");

        firstEmbed.setTimestamp(null);
        secondEmbed.setTimestamp(null);

        final List<DiscordEmbed> embeds = List.of(firstEmbed, secondEmbed);

        assertPayload("{\"content\":\"Ready\"}", new DiscordWebhook(WEBHOOK_URL, "Ready"));
        assertPayload("{\"embeds\":[{\"title\":\"First\"}]}", new DiscordWebhook(WEBHOOK_URL, firstEmbed));
        assertPayload("{\"embeds\":[{\"title\":\"First\"},{\"title\":\"Second\"}]}", new DiscordWebhook(WEBHOOK_URL, embeds));
        assertPayload("{\"content\":\"Ready\",\"embeds\":[{\"title\":\"First\"}]}", new DiscordWebhook(WEBHOOK_URL, "Ready", firstEmbed));
        assertPayload("{\"content\":\"Ready\",\"embeds\":[{\"title\":\"First\"},{\"title\":\"Second\"}]}", new DiscordWebhook(WEBHOOK_URL, "Ready", embeds));
    }

    @Test
    void convenienceEmbedConstructorsSupplyTheirPropertiesAndDefaultTimestamp() {
        final Color color = new Color(12, 34, 56, 78);

        assertEmbedPayload(new DiscordEmbed(), Map.of());
        assertEmbedPayload(new DiscordEmbed("Status"), Map.of("title", "Status"));
        assertEmbedPayload(new DiscordEmbed("Status", "Ready"), Map.of("title", "Status", "description", "Ready"));
        assertEmbedPayload(new DiscordEmbed("Status", "Ready", color), Map.of("title", "Status", "description", "Ready", "color", color.getRGB() & 0xFFFFFF));
    }

    @Test
    void fullEmbedConstructorSerializesRgbTimestampAndNestedPayloads() {
        final Color color = new Color(87, 242, 135, 12);
        final Instant timestamp = Instant.parse("2026-11-09T08:00:00.123Z");
        final DiscordAuthor author = new DiscordAuthor("Deployment", "https://example.com", "https://example.com/author.png");
        final DiscordFooter footer = new DiscordFooter("Production", "https://example.com/footer.png");
        final DiscordField field = new DiscordField("Result", "Ready", true);

        final DiscordEmbed embed = new DiscordEmbed("Status", "Deployed", "https://example.com/status", color, timestamp, List.of(field), author, footer);

        assertEquals(Map.of(
                "title", "Status",
                "description", "Deployed",
                "url", "https://example.com/status",
                "color", color.getRGB() & 0xFFFFFF,
                "timestamp", timestamp.toString(),
                "author", author.toJsonMap(),
                "footer", footer.toJsonMap(),
                "fields", List.of(field.toJsonMap())
        ), embed.toJsonMap());
    }

    @Test
    void authorFooterAndFieldConstructorsSerializeTheirSuppliedValuesAndDefaults() {
        final Map<String, Object> authorMap = new DiscordAuthor().toJsonMap();
        final Map<String, Object> footerMap = new DiscordFooter().toJsonMap();
        final Map<String, Object> fieldMap = new DiscordField().toJsonMap();

        assertNullEntries(authorMap, "name", "url", "icon_url");
        assertNullEntries(footerMap, "text", "icon_url");
        assertNullEntries(fieldMap, "name", "value");
        assertEquals("{}", UtilJson.toJson(authorMap));
        assertEquals("{}", UtilJson.toJson(footerMap));
        assertEquals("{\"inline\":false}", UtilJson.toJson(fieldMap));

        assertEquals("{\"name\":\"Deployment\"}", UtilJson.toJson(new DiscordAuthor("Deployment").toJsonMap()));
        assertEquals("{\"text\":\"Production\"}", UtilJson.toJson(new DiscordFooter("Production").toJsonMap()));
        assertEquals(Map.of("name", "Deployment", "url", "home", "icon_url", "author.png"), new DiscordAuthor("Deployment", "home", "author.png").toJsonMap());
        assertEquals(Map.of("text", "Production", "icon_url", "footer.png"), new DiscordFooter("Production", "footer.png").toJsonMap());
        assertEquals(Map.of("name", "Result", "value", "Ready", "inline", false), new DiscordField("Result", "Ready").toJsonMap());
        assertEquals(Map.of("name", "Result", "value", "Ready", "inline", true), new DiscordField("Result", "Ready", true).toJsonMap());
    }

    private static void assertNullEntries(final Map<String, Object> map, final String... keys) {
        for (final String key : keys) {
            assertTrue(map.containsKey(key), key);
            assertNull(map.get(key), key);
        }
    }

    private static void assertPayload(final String expectedJson, final DiscordWebhook webhook) {
        final Map<String, Object> map = webhook.toJsonMap();
        final String json = UtilJson.toJson(map);

        assertFalse(map.containsKey("url"));
        assertFalse(json.contains(WEBHOOK_URL));
        assertEquals(expectedJson, json);
    }

    private static void assertEmbedPayload(final DiscordEmbed embed, final Map<String, Object> expectedProperties) {
        final Map<String, Object> map = embed.toJsonMap();

        assertNotNull(embed.getTimestamp());
        assertEquals(embed.getTimestamp().toString(), map.get("timestamp"));

        map.remove("timestamp");

        map.values().removeIf(value -> value == null);

        assertEquals(expectedProperties, map);
    }
}