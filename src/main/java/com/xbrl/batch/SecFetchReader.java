package com.xbrl.batch;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.batch.item.ItemReader;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.Arrays;
import java.util.LinkedList;
import java.util.Queue;

/**
 * Spring Batch ItemReader — fetches company facts from SEC EDGAR API.
 * <p>
 * WHAT IT READS:
 * SEC's companyfacts endpoint returns ALL XBRL facts ever reported
 * by a company across ALL filings in one JSON response.
 * One call per company = complete financial history.
 * <p>
 * SEC API URL format:
 * https://data.sec.gov/api/xbrl/companyfacts/CIK{10-digit-CIK}.json
 * <p>
 * CACHING STRATEGY:
 * SEC JSON files are large (5-20MB per company). We save them to
 * data/raw/ on first fetch. Subsequent runs use the cached file.
 * This simulates the GCS data lake layer — raw source files stored
 * cheaply, pipeline reads from local cache not live API.
 * <p>
 * IDEMPOTENCY:
 * If data/raw/{CIK}.json already exists → skip API call, use cache.
 * This is the first layer of idempotency (file level).
 * The second layer is the database UNIQUE constraint on natural key.
 * <p>
 * SPRING BATCH READER CONTRACT:
 * read() returns one item at a time, returns null when exhausted.
 * Here: one item = one (company CIK, JsonNode of their facts).
 * The ItemProcessor will then expand each company's JSON into
 * individual Fact objects.
 * <p>
 * RATE LIMITING:
 * SEC requires User-Agent header and recommends max 10 req/sec.
 * We fetch one company at a time with a small delay — well within limits.
 */
@Component
public class SecFetchReader implements ItemReader<CompanyFactsJson> {

    private static final Logger log =
            LoggerFactory.getLogger(SecFetchReader.class);

    @Value("${xbrl.sec.api.base-url}")
    private String baseUrl;

    @Value("${xbrl.sec.api.user-agent}")
    private String userAgent;

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(30))
            .build();

    // Queue of companies to process — loaded once on first read()
    private Queue<String[]> companyQueue;
    private boolean initialized = false;

    // Hardcoded for Stage 2 — in Stage 3 we'll move to config
    private static final String[][] COMPANIES = {
            {"CIK0001326801", "Meta Platforms Inc"},
            {"CIK0001652044", "Alphabet Inc"}
    };

    /**
     * Returns one CompanyFactsJson per call.
     * Returns null when all companies have been processed
     * (Spring Batch stops reading when null is returned).
     */
    @Override
    public CompanyFactsJson read() throws Exception {
        if (!initialized) {
            companyQueue = new LinkedList<>();
            companyQueue.addAll(Arrays.asList(COMPANIES));

            initialized = true;
            log.info("SecFetchReader initialized with {} companies",
                    companyQueue.size());
        }

        if (companyQueue.isEmpty()) {
            log.info("All companies processed — reader exhausted");
            return null; // Spring Batch stops here
        }

        String[] company = companyQueue.poll();
        String cik = company[0];
        String name = company[1];

        log.info("Reading company facts: {} ({})", name, cik);
        JsonNode factsJson = fetchOrLoadFromCache(cik);

        return new CompanyFactsJson(cik, name, factsJson);
    }

    /**
     * Fetch from SEC API or load from local cache.
     * <p>
     * Cache location: data/raw/{CIK}.json
     * Cache hit: file exists → load from disk (fast, no API call)
     * Cache miss: file doesn't exist → fetch from API → save → return
     * <p>
     * This simulates the GCS raw layer:
     * Original source files stored cheaply, pipeline reads from cache.
     */
    private JsonNode fetchOrLoadFromCache(String cik) throws Exception {
        Path cachePath = Paths.get("data/raw/" + cik + ".json");
        Files.createDirectories(cachePath.getParent());

        if (Files.exists(cachePath)) {
            log.info("Cache hit for {} — loading from {}", cik, cachePath);
            return objectMapper.readTree(cachePath.toFile());
        }

        log.info("Cache miss for {} — fetching from SEC API", cik);
        JsonNode result = fetchFromSecApi(cik);

        // Save to cache for future runs
        objectMapper.writeValue(cachePath.toFile(), result);
        log.info("Cached {} facts to {}", cik, cachePath);

        return result;
    }

    private JsonNode fetchFromSecApi(String cik) throws Exception {
        // SEC CIK format: 10 digits, zero-padded
        // CIK0001326801 → 0001326801
        String cikNumber = cik.replace("CIK", "");
        String url = baseUrl + "/CIK" + cikNumber + ".json";

        log.info("Fetching: {}", url);

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(url))
                // SEC requires User-Agent identifying your application
                // Without this, SEC may block the request
                .header("User-Agent", userAgent)
                .header("Accept", "application/json")
                .timeout(Duration.ofSeconds(60))
                .GET()
                .build();

        HttpResponse<String> response = httpClient.send(
                request, HttpResponse.BodyHandlers.ofString());

        if (response.statusCode() != 200) {
            throw new IOException(
                    "SEC API returned " + response.statusCode() +
                            " for " + cik);
        }

        // Small delay between companies — respect SEC rate limits
        Thread.sleep(500);

        return objectMapper.readTree(response.body());
    }

    /**
     * Resets reader state — allows re-running the job
     * in the same Spring context (used in tests).
     */
    public void reset() {
        initialized = false;
        companyQueue = null;
    }
}