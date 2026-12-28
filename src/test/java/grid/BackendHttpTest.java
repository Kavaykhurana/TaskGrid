package grid;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.*;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;

@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {"GRID_MODE=all", "GRID_ACTIVE_RUNS=2", "GRID_AI_KEY=", "GRID_SECRET=backend-http-test-secret-32-bytes-long"})
class BackendHttpTest {
    @Container static final PostgreSQLContainer sql = new PostgreSQLContainer("postgres:16-alpine");
    @DynamicPropertySource static void properties(DynamicPropertyRegistry p) {
        p.add("spring.datasource.url", sql::getJdbcUrl);
        p.add("spring.datasource.username", sql::getUsername);
        p.add("spring.datasource.password", sql::getPassword);
    }
    @LocalServerPort int port;
    @Autowired JdbcTemplate db;
    @Autowired Access access;
    final ObjectMapper json = new ObjectMapper();
    final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    record Reply(int status, JsonNode body, String cookie) {}
    Reply request(String method, String path, String token, Object body, String... headers) throws Exception {
        var b = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).timeout(Duration.ofSeconds(10));
        if (token != null) b.header("Authorization", "Bearer " + token);
        for (int i=0;i<headers.length;i+=2) b.header(headers[i],headers[i+1]);
        b.header("Content-Type","application/json");
        b.method(method,body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)));
        var response = client.send(b.build(),HttpResponse.BodyHandlers.ofString());
        String text=response.body();
        return new Reply(response.statusCode(), text.isBlank() ? json.nullNode() : json.readTree(text),
            response.headers().firstValue("Set-Cookie").orElse(""));
    }
    Map<String,Object> definition(String type, Map<String,Object> config) {
        return Map.of("nodes",List.of(Map.of("id","root","type",type,"config",config)),"edges",List.of());
    }
    Map<String,Object> draft(String name, Object definition) { return Map.of("name",name,"definition",definition); }
    String workspace(String token) throws Exception {
        var response=request("GET","/api/workspaces",token,null);
        assertEquals(200,response.status());
        return response.body().get(0).get("id").asText();
    }
    String register(String email) throws Exception {
        var response=request("POST","/api/auth/register",null,Map.of("email",email,"password","correct horse battery"));
        assertEquals(200,response.status());
        assertTrue(response.cookie().contains("HttpOnly"));
        assertTrue(response.cookie().contains("SameSite=Strict"));
        return response.body().get("token").asText();
    }
    void status(int expected, String method, String path, String token, Object body) throws Exception {
        assertEquals(expected, request(method,path,token,body).status(),method+" "+path);
    }
    @Test void identityTenantRolesCredentialsWebhooksVersionsAndExecution() throws Exception {
        status(401,"GET","/api/workspaces",null,null);
        status(401,"GET","/api/workspaces","invalid",null);
        status(400,"POST","/api/auth/register",null,Map.of("email","bad","password","x"));
        String owner=register("owner@backend.example"), viewer=register("viewer@backend.example"), outsider=register("outsider@backend.example");
        status(409,"POST","/api/auth/register",null,Map.of("email","OWNER@backend.example","password","correct horse battery"));
        status(401,"POST","/api/auth/login",null,Map.of("email","owner@backend.example","password","wrong password"));
        assertEquals(403, request("POST","/api/auth/login",null,Map.of("email","owner@backend.example","password","correct horse battery"),"Sec-Fetch-Site","cross-site").status());
        var login=request("POST","/api/auth/login",null,Map.of("email","OWNER@backend.example","password","correct horse battery"));
        assertEquals(200,login.status());
        String oldCookie=login.cookie().split(";",2)[0];
        var refresh=request("POST","/api/auth/refresh",null,null,"Cookie",oldCookie);
        assertEquals(200,refresh.status());
        assertNotEquals(oldCookie,refresh.cookie().split(";",2)[0]);
        assertEquals(401,request("POST","/api/auth/refresh",null,null,"Cookie",oldCookie).status());
        String rotated=refresh.cookie().split(";",2)[0];
        assertEquals(200,request("POST","/api/auth/logout",null,null,"Cookie",rotated).status());
        assertEquals(401,request("POST","/api/auth/refresh",null,null,"Cookie",rotated).status());
        String w=workspace(owner), base="/api/workspaces/"+w;
        status(403,"GET",base+"/workflows",outsider,null);
        status(200,"POST",base+"/members",owner,Map.of("email","viewer@backend.example","role","VIEWER"));
        status(400,"POST",base+"/members",owner,Map.of("email","owner@backend.example","role","VIEWER"));
        status(200,"GET",base+"/members",viewer,null);
        status(403,"GET",base+"/audit",viewer,null);
        status(403,"PUT",base+"/credentials/test",viewer,Map.of("value","longsecret","host","api.github.com"));
        status(403,"GET",base+"/credentials",viewer,null);
        var normal=definition("WEBHOOK",Map.of());
        status(403,"POST",base+"/workflows",viewer,draft("denied",normal));
        var flow=request("POST",base+"/workflows",owner,draft("basic",normal));
        assertEquals(200,flow.status());
        String f=flow.body().get("id").asText(), flowPath=base+"/workflows/"+f;
        int version=flow.body().get("version").asInt();
        var update=new LinkedHashMap<>(draft("updated",normal)); update.put("version",version);
        assertEquals(200,request("PUT",flowPath,owner,update).status());
        status(409,"PUT",flowPath,owner,update);
        assertEquals(2,request("GET",flowPath+"/versions",viewer,null).body().size());
        status(404,"POST","/api/workspaces/"+workspace(outsider)+"/workflows/"+f+"/runs",outsider,Map.of());
        status(403,"POST",flowPath+"/runs",viewer,Map.of());
        status(200,"PUT",base+"/credentials/provider",owner,Map.of("value","supersecretvalue","host","api.github.com"));
        var credentials=request("GET",base+"/credentials",owner,null);
        assertFalse(credentials.body().toString().contains("supersecretvalue"));
        assertEquals("supersecretvalue",access.secret(UUID.fromString(w),"provider","api.github.com"));
        assertThrows(IllegalArgumentException.class,()->access.secret(UUID.fromString(w),"provider","example.com"));
        byte[] sealed=db.queryForObject("select encrypted from credentials where workspace=? and name='provider'",byte[].class,UUID.fromString(w));
        assertFalse(new String(sealed,java.nio.charset.StandardCharsets.UTF_8).contains("supersecretvalue"));
        assertThrows(IllegalStateException.class,()->access.crypt(UUID.randomUUID(),"provider","api.github.com",sealed,false));
        status(200,"GET",base+"/oauth2",owner,null);
        status(403,"POST",base+"/credentials/provider/oauth2",owner,null);
        status(200,"PUT",base+"/credentials/webhook",owner,Map.of("value","webhooksecret"));
        String hook="/api/hooks/"+flow.body().get("hook").asText();
        assertEquals(401,request("POST",hook,null,Map.of(),"X-Signature","0".repeat(64)).status());
        String signature=HexFormat.of().formatHex(Access.hmac("webhooksecret","{}"));
        var hooked=request("POST",hook,null,Map.of(),"X-Signature",signature); assertEquals(200,hooked.status());
        String run=hooked.body().get("id").asText();
        await().atMost(Duration.ofSeconds(8)).until(()->"SUCCEEDED".equals(db.queryForObject("select status from runs where id=?",String.class,UUID.fromString(run))));
        status(200,"GET",base+"/runs/"+run,viewer,null);
        status(403,"GET",base+"/runs/"+run,outsider,null);
        status(404,"GET","/api/workspaces/"+workspace(outsider)+"/runs/"+run,outsider,null);
        status(404,"POST",base+"/runs/"+run+"/retry",owner,null);
        status(400,"POST",base+"/runs/"+run+"/cancel",owner,null);
        status(200,"POST",base+"/ai",owner,Map.of("prompt","summarize data"));
        status(200,"POST",base+"/explain",viewer,Map.of("prompt","HTTP failed"));
        status(403,"POST",base+"/ai",viewer,Map.of("prompt","summarize data"));
        status(200,"DELETE",base+"/credentials/provider",owner,null);
        status(200,"GET",base+"/audit",owner,null);
        status(200,"DELETE",base+"/members/viewer@backend.example",owner,null);
        status(403,"GET",base+"/runs",viewer,null);
        status(200,"DELETE",flowPath,owner,null);
        status(404,"POST",flowPath+"/runs",owner,Map.of());
        status(404,"GET",flowPath+"/versions",owner,null);
        assertEquals(404,request("POST",hook,null,Map.of(),"X-Signature",signature).status());
    }

    @Test void branchJoinsQuotasCancellationRetriesAndSchedules() throws Exception {
        String token=register("engine@backend.example"), w=workspace(token), base="/api/workspaces/"+w;
        Object graph=json.readValue("""
            {"nodes":[{"id":"start","type":"WEBHOOK","config":{}},
              {"id":"yes","type":"CONDITION","config":{"field":"go","equals":true}},
              {"id":"left","type":"TRANSFORM","config":{"field":"selected","value":"left"}},
              {"id":"right","type":"TRANSFORM","config":{"field":"selected","value":"right"}},
              {"id":"join","type":"WEBHOOK","config":{}}],
             "edges":[{"source":"start","target":"yes"},{"source":"yes","target":"left","branch":true},
             {"source":"yes","target":"right","branch":false},{"source":"left","target":"join"},{"source":"right","target":"join"}]}
            """,Object.class);
        var flow=request("POST",base+"/workflows",token,draft("branches",graph));
        assertEquals(200,flow.status());
        String path=base+"/workflows/"+flow.body().get("id").asText();
        String run=request("POST",path+"/runs",token,Map.of("go",true)).body().get("id").asText();
        await().atMost(Duration.ofSeconds(8)).until(()->"SUCCEEDED".equals(db.queryForObject("select status from runs where id=?",String.class,UUID.fromString(run))));
        var tasks=request("GET",base+"/runs/"+run,token,null).body().get("tasks");
        assertEquals("SKIPPED",tasks.get(3).get("status").asText());
        assertEquals("left",tasks.get(4).get("output").get("selected").asText());
        var slow=request("POST",base+"/workflows",token,draft("slow",definition("DELAY",Map.of("ms",15000))));
        String slowPath=base+"/workflows/"+slow.body().get("id").asText();
        String a=request("POST",slowPath+"/runs",token,Map.of()).body().get("id").asText();
        String b=request("POST",slowPath+"/runs",token,Map.of()).body().get("id").asText();
        status(400,"POST",slowPath+"/runs",token,Map.of());
        status(200,"POST",base+"/runs/"+a+"/cancel",token,null);
        status(200,"POST",base+"/runs/"+b+"/cancel",token,null);
        assertEquals(0,db.queryForObject("select count(*) from tasks where run_id in (?,?) and status in ('RUNNING','READY','WAITING')",Integer.class,UUID.fromString(a),UUID.fromString(b)));
        var failure=request("POST",base+"/workflows",token,draft("failure",definition("JSON",Map.of("field","absent"))));
        String failPath=base+"/workflows/"+failure.body().get("id").asText();
        String failed=request("POST",failPath+"/runs",token,Map.of()).body().get("id").asText();
        await().atMost(Duration.ofSeconds(20)).until(()->"FAILED".equals(db.queryForObject("select status from runs where id=?",String.class,UUID.fromString(failed))));
        assertEquals(3,db.queryForObject("select attempts from tasks where run_id=?",Integer.class,UUID.fromString(failed)));
        var retried=request("POST",base+"/runs/"+failed+"/retry",token,null); assertEquals(200,retried.status());
        assertNotEquals(failed,retried.body().get("id").asText());
        status(200,"POST",base+"/runs/"+retried.body().get("id").asText()+"/cancel",token,null);
        var schedule=new LinkedHashMap<>(draft("cron",definition("WEBHOOK",Map.of()))); schedule.put("cron","0 0 0 * * *");
        var cron=request("POST",base+"/workflows",token,schedule); assertEquals(200,cron.status());
        UUID scheduled=UUID.fromString(cron.body().get("id").asText());
        db.update("update workflows set next_at=now()-interval '1 second' where id=?",scheduled);
        await().atMost(Duration.ofSeconds(5)).until(()->db.queryForObject("select count(*) from runs where workflow=?",Integer.class,scheduled)==1);
        assertTrue(db.queryForObject("select next_at>now() from workflows where id=?",Boolean.class,scheduled));
        schedule.put("cron","bad cron"); status(400,"POST",base+"/workflows",token,schedule);
    }
    @Test void revokedMemberStreamClosesAndIndependentTasksRunTogether() throws Exception {
        String owner=register("stream-owner@backend.example"), viewer=register("stream-viewer@backend.example");
        String w=workspace(owner), base="/api/workspaces/"+w;
        status(200,"POST",base+"/members",owner,Map.of("email","stream-viewer@backend.example","role","VIEWER"));
        var req=HttpRequest.newBuilder(URI.create("http://localhost:"+port+base+"/events"))
            .header("Authorization","Bearer "+viewer).build();
        var stream=client.send(req,HttpResponse.BodyHandlers.ofInputStream());
        assertEquals(200,stream.statusCode());
        try(var reader=new java.io.BufferedReader(new java.io.InputStreamReader(stream.body()))) {
            assertTrue(reader.readLine().startsWith("data:"));
            assertEquals("",reader.readLine());
            status(200,"DELETE",base+"/members/stream-viewer@backend.example",owner,null);
            var closed=java.util.concurrent.CompletableFuture.supplyAsync(()->{
                try {String line; while((line=reader.readLine())!=null) if(line.startsWith("data:"))return false;}
                catch(java.io.IOException ended) {}
                return true;
            });
            assertTrue(closed.get(6,java.util.concurrent.TimeUnit.SECONDS));
        }
        var graph=Map.of("nodes",List.of(
            Map.of("id","left","type","DELAY","config",Map.of("ms",1500)),
            Map.of("id","right","type","DELAY","config",Map.of("ms",1500))),"edges",List.of());
        var flow=request("POST",base+"/workflows",owner,draft("parallel",graph));
        String run=request("POST",base+"/workflows/"+flow.body().get("id").asText()+"/runs",owner,Map.of()).body().get("id").asText();
        await().atMost(Duration.ofSeconds(6)).until(()->"SUCCEEDED".equals(db.queryForObject("select status from runs where id=?",String.class,UUID.fromString(run))));
        assertTrue(db.queryForObject("select extract(epoch from max(started_at)-min(started_at))*1000 < 700 from tasks where run_id=?",Boolean.class,UUID.fromString(run)));
    }

}
