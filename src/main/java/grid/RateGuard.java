package grid;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
class RateGuard extends OncePerRequestFilter {
    private static final DefaultRedisScript<Long> HIT = new DefaultRedisScript<>(
            "local n=redis.call('INCR',KEYS[1]); if n==1 then redis.call('EXPIRE',KEYS[1],65) end; return n", Long.class);
    private final ObjectProvider<StringRedisTemplate> redis;
    private final boolean local;
    private final int limit;
    private final Map<String, Integer> counts = new HashMap<>();
    private long minute;

    RateGuard(ObjectProvider<StringRedisTemplate> redis, @Value("${GRID_MODE:all}") String mode,
              @Value("${GRID_RATE_LIMIT:1200}") int limit) {
        this.redis = redis;
        this.local = mode.equals("all");
        this.limit = limit;
    }

    private synchronized int hit(String key, long window) {
        if (minute != window) {
            counts.clear();
            minute = window;
        }
        if (counts.size() >= 50000 && !counts.containsKey(key)) return Integer.MAX_VALUE;
        return counts.merge(key, 1, Integer::sum);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if (request.getRequestURI().startsWith("/api/")) {
            boolean auth = request.getRequestURI().startsWith("/api/auth/");
            long now = System.currentTimeMillis() / 1000;
            String key = "taskgrid:rate:" + (now / 60) + ":" + auth + ":" + request.getRemoteAddr();
            try {
                long n = local ? hit(key, now / 60) : redis.getObject().execute(HIT, List.of(key));
                if (n > (auth ? 120 : limit)) {
                    response.setHeader("Retry-After", Long.toString(60 - now % 60));
                    response.setStatus(429);
                    return;
                }
            } catch (DataAccessException unavailable) {
                response.setStatus(503);
                return;
            }
        }
        chain.doFilter(request, response);
    }
}
