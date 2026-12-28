package grid;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.hc.client5.http.DnsResolver;
import org.apache.hc.client5.http.classic.methods.HttpUriRequestBase;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.io.entity.ByteArrayEntity;
import org.apache.hc.core5.util.Timeout;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.stereotype.Component;

import java.net.*;
import java.util.*;

@Component
public class Nodes {
    private final ObjectMapper json;
    private final Access access;
    private final Intelligence ai;
    private final ObjectProvider<JavaMailSender> mail;
    private final List<String> hosts;

    public Nodes(ObjectMapper json,Access access,Intelligence ai,ObjectProvider<JavaMailSender> mail,
                 @Value("${GRID_HTTP_HOSTS:api.open-meteo.com,jsonplaceholder.typicode.com,api.github.com}") List<String> hosts) {
        this.json=json;
        this.access=access;
        this.ai=ai;
        this.mail=mail;
        this.hosts=hosts;
    }

    private static String required(Map<String,Object> cfg,String key) {
        if (cfg.get(key) instanceof String s && !s.isBlank() && s.length()<=4096 && !s.contains("\n") && !s.contains("\r")) return s;
        throw new IllegalArgumentException("Invalid "+key);
    }

    static void validate(String type,Map<String,Object> cfg) {
        if (!(cfg.getOrDefault("priority",0) instanceof Integer p) || p<0 || p>9)
            throw new IllegalArgumentException("Priority must be 0–9");
        switch (type) {
            case "DELAY" -> {
                if (!(cfg.get("ms") instanceof Integer ms) || ms<0 || ms>15000)
                    throw new IllegalArgumentException("Delay must be 0–15000 ms");
            }
            case "HTTP" -> {
                URI uri=URI.create(required(cfg,"url"));
                if (!"https".equals(uri.getScheme()) || uri.getHost()==null || uri.getUserInfo()!=null ||
                    (uri.getPort()!=-1 && uri.getPort()!=443) || uri.getFragment()!=null ||
                    !Set.of("GET","POST").contains(cfg.getOrDefault("method","GET")))
                    throw new IllegalArgumentException("Expected HTTPS GET or POST on port 443");
            }
            case "EMAIL" -> {
                required(cfg,"subject");
                if (!required(cfg,"to").matches("[^@,;<>\\s]+@[^@,;<>\\s]+\\.[^@,;<>\\s]+"))
                    throw new IllegalArgumentException("Invalid recipient");
            }
            case "AI" -> required(cfg,"prompt");
            case "CONDITION","TRANSFORM","JSON" -> {
                required(cfg,"field");
                if ((type.equals("CONDITION") && !cfg.containsKey("equals")) ||
                    (type.equals("TRANSFORM") && !cfg.containsKey("value")))
                    throw new IllegalArgumentException("Missing node value");
            }
            case "WEBHOOK" -> {}
            default -> throw new IllegalArgumentException("Unsupported node type");
        }
    }

    public Object execute(UUID workspace,String key,String type,Map<String,Object> cfg,Object input) throws Exception {
        validate(type,cfg);
        String field=(String)cfg.get("field");
        return switch (type) {
            case "WEBHOOK" -> input;
            case "DELAY" -> {
                Thread.sleep((int)cfg.get("ms"));
                yield input;
            }
            case "JSON" -> lookup(input instanceof String s?json.readValue(s,Object.class):input,field);
            case "CONDITION" -> Objects.equals(String.valueOf(lookup(input,field)),String.valueOf(cfg.get("equals")));
            case "TRANSFORM" -> {
                Map<String,Object> copy=new LinkedHashMap<>();
                if (input instanceof Map<?,?> map) map.forEach((k,v)->copy.put(k.toString(),v));
                else copy.put("input",input);
                copy.put(field,cfg.get("value"));
                yield copy;
            }
            case "AI" -> ai.text(cfg.get("prompt")+"\nData:\n"+json.writeValueAsString(input));
            case "EMAIL" -> {
                var message=new SimpleMailMessage();
                message.setTo((String)cfg.get("to"));
                message.setSubject((String)cfg.get("subject"));
                message.setText(json.writeValueAsString(input));
                mail.getObject().send(message);
                yield Map.of("sent",true);
            }
            case "HTTP" -> http(workspace,key,cfg,input);
            default -> throw new IllegalArgumentException("Unsupported node");
        };
    }

    private Object lookup(Object value,String field) {
        for (String segment:field.split("\\.",-1)) {
            if (value instanceof Map<?,?> map && map.containsKey(segment)) value=map.get(segment);
            else if (value instanceof List<?> list) value=list.get(Integer.parseInt(segment));
            else throw new IllegalArgumentException("Missing field");
        }
        return value;
    }

    static boolean external(InetAddress address) {
        if (!(address instanceof Inet4Address) || address.isAnyLocalAddress() || address.isLoopbackAddress() ||
            address.isLinkLocalAddress() || address.isSiteLocalAddress() || address.isMulticastAddress()) return false;
        var ip=address.getAddress();
        int a=ip[0]&255,b=ip[1]&255,c=ip[2]&255;
        return a>0 && a<224 && !(a==100 && b>=64 && b<=127) &&
            !(a==192 && (b==0 || (b==88 && c==99))) && !(a==198 && (b==18 || b==19 || b==51)) &&
            !(a==203 && b==0 && c==113) && !address.getHostAddress().equals("168.63.129.16");
    }

    private Object http(UUID workspace,String key,Map<String,Object> cfg,Object input) throws Exception {
        URI uri=URI.create((String)cfg.get("url"));
        String host=uri.getHost();
        if (!hosts.contains(host)) throw new IllegalArgumentException("Host not allowed");
        // Resolve once and constrain the actual socket, including retries at the transport layer.
        InetAddress[] approved=Arrays.stream(InetAddress.getAllByName(host)).filter(Nodes::external).toArray(InetAddress[]::new);
        if (approved.length==0) throw new UnknownHostException();
        var pool=PoolingHttpClientConnectionManagerBuilder.create()
            .setDnsResolver(new DnsResolver() {
                public InetAddress[] resolve(String name) throws UnknownHostException {
                    if (!host.equals(name)) throw new UnknownHostException();
                    return approved;
                }
                public String resolveCanonicalHostname(String name) { return host; }
            })
            .setDefaultConnectionConfig(ConnectionConfig.custom().setConnectTimeout(Timeout.ofSeconds(3))
                .setSocketTimeout(Timeout.ofSeconds(8)).build()).build();
        try (var client=HttpClients.custom().setConnectionManager(pool).disableRedirectHandling()
                .disableCookieManagement().disableAutomaticRetries().disableContentCompression().build()) {
            String method=(String)cfg.getOrDefault("method","GET");
            var req=new HttpUriRequestBase(method,uri);
            req.setHeader("Idempotency-Key",key);
            String name=(String)cfg.get("credential");
            String token=name==null || name.isBlank()?null:access.secret(workspace,name,host);
            if (token!=null) req.setHeader("Authorization","Bearer "+token);
            if ("POST".equals(method)) req.setEntity(new ByteArrayEntity(json.writeValueAsBytes(input),ContentType.APPLICATION_JSON));
            return client.execute(req,response -> {
                if (response.getCode()/100!=2) throw new java.io.IOException("Upstream rejected");
                if (response.getEntity()==null) return Map.of("status",response.getCode());
                var bytes=response.getEntity().getContent().readNBytes(65537);
                if (bytes.length>65536) throw new java.io.IOException("Response too large");
                Object body=json.readValue(bytes,Object.class);
                if (token!=null && containsSecret(body, token)) throw new java.io.IOException("Reflected credential");
                return redact(body);
            });
        }
    }

    static boolean containsSecret(Object value, String token) {
        if (value instanceof Map<?,?> map)
            return map.entrySet().stream().anyMatch(e -> e.getKey().toString().contains(token) || containsSecret(e.getValue(), token));
        if (value instanceof List<?> list) return list.stream().anyMatch(v -> containsSecret(v, token));
        return value != null && value.toString().contains(token);
    }

    static Object redact(Object value) {
        if (value instanceof Map<?,?> map) {
            Map<String,Object> safe=new LinkedHashMap<>();
            map.forEach((k,v)->safe.put(k.toString(),k.toString().matches("(?i).*(authorization|token|secret|password|api[_-]?key|cookie).*")?"[redacted]":redact(v)));
            return safe;
        }
        if (value instanceof List<?> list) return list.stream().map(Nodes::redact).toList();
        return value;
    }
}
