package com.nsurely.portfolio;

import com.nsurely.integration.live.ProviderHttp;
import java.util.Base64;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/** Malware scan through the contracted scanner at {@code nsurely.providers.malware.url}. */
@Component
@ConditionalOnProperty(name = "nsurely.documents.scanner", havingValue = "LIVE")
public class HttpUploadScanner implements UploadScanner {

    private final ProviderHttp http;
    private final String url;
    private final String token;

    public HttpUploadScanner(ProviderHttp http, @Value("${nsurely.providers.malware.url}") String url,
            @Value("${nsurely.providers.malware.token:}") String token) {
        this.http = http;
        this.url = url;
        this.token = token;
    }

    @Override
    public String name() {
        return "Live malware scanner";
    }

    @Override
    public Verdict scan(String fileName, byte[] bytes) {
        var body = http.post(url, token, Map.of("fileName", fileName == null ? "upload" : fileName, "contentBase64",
                Base64.getEncoder().encodeToString(bytes)));
        String result = body.path("result").asText(NOT_SCANNED);
        if (!CLEAN.equals(result) && !INFECTED.equals(result)) {
            result = NOT_SCANNED;
        }
        return new Verdict(result, body.path("detail").asText("Live scanner"));
    }
}
