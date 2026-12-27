package com.careclaim.assistant;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.server.ResponseStatusException;

@Component
@Profile("demo")
@ConditionalOnProperty(prefix = "careclaim.assistant", name = "enabled", havingValue = "true")
class OpenAiAssistantProvider implements AssistantProvider {
    private static final Map<String, String> STRING = Map.of("type", "string");
    private static final Map<String, Object> FACT = Map.of("type", "object", "additionalProperties", false,
        "properties", Map.of("label", STRING, "value", STRING, "source", STRING),
        "required", List.of("label", "value", "source"));
    private static final Map<String, Object> FORMAT = Map.of("type", "json_schema", "name", "careclaim_assistance",
        "strict", true, "schema", Map.of("type", "object", "additionalProperties", false,
            "properties", Map.of("summary", STRING, "facts", Map.of("type", "array", "items", FACT),
                "uncertainties", Map.of("type", "array", "items", STRING)),
            "required", List.of("summary", "facts", "uncertainties")));
    private final RestClient client;
    private final ObjectMapper mapper;
    private final String model;

    OpenAiAssistantProvider(RestClient.Builder builder, ObjectMapper mapper, @Value("${OPENAI_API_KEY:}") String key,
                            @Value("${CARECLAIM_AI_MODEL:}") String model) {
        this.mapper = mapper;
        this.model = model;
        if (key.isBlank() || model.isBlank()) {
            client = null;
        } else {
            var request = new SimpleClientHttpRequestFactory();
            request.setConnectTimeout(Duration.ofSeconds(5));
            request.setReadTimeout(Duration.ofSeconds(40));
            client = builder.baseUrl("https://api.openai.com/v1")
                .defaultHeaders(headers -> headers.setBearerAuth(key)).requestFactory(request).build();
        }
    }

    @Override
    public boolean available() {
        return client != null;
    }

    @Override
    public JsonNode analyze(String instructions, String source) {
        if (client == null) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Assistant credentials are not configured.");
        try {
            JsonNode response = client.post().uri("/responses").contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("model", model, "instructions", instructions, "input", source,
                    "store", false, "max_output_tokens", 2000, "text", Map.of("format", FORMAT)))
                .retrieve().body(JsonNode.class);
            if (response != null) {
                StringBuilder text = new StringBuilder();
                for (JsonNode item : response.path("output")) {
                    if (!item.path("type").asText().equals("message")) continue;
                    for (JsonNode content : item.path("content")) {
                        if (content.path("type").asText().equals("output_text")) text.append(content.path("text").asText());
                    }
                }
                if (!text.isEmpty()) {
                    JsonNode result = mapper.readTree(text.toString());
                    if (result.path("summary").isTextual() && result.path("facts").isArray()
                        && result.path("uncertainties").isArray()) return result;
                }
            }
        } catch (RestClientException | JsonProcessingException ignored) {
            // Upstream responses and application data are omitted from logs.
        }
        throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "The assistant did not return a usable response.");
    }
}
