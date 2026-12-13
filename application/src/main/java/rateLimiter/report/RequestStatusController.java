package rateLimiter.report;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import rateLimiter.queue.KeyConfigRepository;

/**
 * Lets the caller of POST /proxy ask what happened to a request it sent, using the
 * {@code requestId} from the 202 answer: {@code GET /proxy/requests/{id}} with the same API key.
 * A key can only see its own requests; anything else is a plain 404.
 */
@RestController
@RequestMapping("/proxy/requests")
public class RequestStatusController {

    private final ObjectMapper mapper = new ObjectMapper();
    private final RequestLog requestLog;
    private final KeyConfigRepository keys;

    public RequestStatusController(RequestLog requestLog, KeyConfigRepository keys) {
        this.requestLog = requestLog;
        this.keys = keys;
    }

    @GetMapping(path = "/{id}", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> status(
            @RequestHeader(value = "X-API-Key", required = false) String apiKey, @PathVariable String id) {
        if (apiKey == null || apiKey.isBlank() || keys.find(apiKey) == null) {
            return ResponseEntity.status(401)
                    .body(Map.of("error", "invalid_api_key", "message", "Missing or unknown API key."));
        }
        Map<Object, Object> r = id.length() > 64 ? null : requestLog.find(id);
        if (r == null || !apiKey.equals(String.valueOf(r.get("apiKey")))) {
            return ResponseEntity.status(404).body(Map.of("error", "request_not_found",
                    "message", "No such request, or it is older than the retention period."));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        for (String f : new String[] { "requestId", "status", "reason", "method", "path", "attempts", "createdAt",
                "updatedAt", "finishedAt", "nextRetryAt", "lastStatus", "lastError", "lastBody" }) {
            Object v = r.get(f);
            if (v != null && !v.toString().isEmpty()) {
                out.put(f, isNumber(f) ? toLong(v) : v);
            }
        }
        out.put("events", parseEvents(requestLog.events(id)));
        return ResponseEntity.ok(out);
    }

    private List<Object> parseEvents(List<Object> raw) {
        List<Object> out = new ArrayList<>(raw.size());
        for (Object line : raw) {
            try {
                out.add(mapper.readValue(line.toString(), Map.class));
            } catch (Exception e) {
                // an unreadable line is skipped rather than failing the whole answer
            }
        }
        return out;
    }

    private static boolean isNumber(String f) {
        return switch (f) {
            case "attempts", "createdAt", "updatedAt", "finishedAt", "nextRetryAt", "lastStatus" -> true;
            default -> false;
        };
    }

    private static Object toLong(Object v) {
        try {
            return Long.parseLong(v.toString());
        } catch (NumberFormatException e) {
            return v;
        }
    }
}
