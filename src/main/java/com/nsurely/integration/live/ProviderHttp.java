package com.nsurely.integration.live;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nsurely.common.exception.ConflictException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import org.springframework.stereotype.Component;

/** Posts JSON to a contracted provider and reads the JSON it returns. */
@Component
public class ProviderHttp {

    private final ObjectMapper mapper;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    public ProviderHttp(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    public JsonNode post(String url, String bearer, Map<String, ?> body) {
        try {
            HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(10))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body)));
            if (bearer != null && !bearer.isBlank()) {
                request.header("Authorization", "Bearer " + bearer.trim());
            }
            HttpResponse<String> response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new ConflictException("The provider at " + url + " returned HTTP " + response.statusCode() + ".");
            }
            return mapper.readTree(response.body().isBlank() ? "{}" : response.body());
        } catch (ConflictException e) {
            throw e;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ConflictException("The provider call was interrupted.");
        } catch (Exception e) {
            throw new ConflictException("The provider call failed: " + e.getMessage());
        }
    }
}
