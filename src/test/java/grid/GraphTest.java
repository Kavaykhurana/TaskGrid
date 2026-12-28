package grid;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import java.net.InetAddress;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class GraphTest {
    final ObjectMapper json=new ObjectMapper();
    final String dag="""
      {"nodes":[
      {"id":"join","type":"WEBHOOK","config":{}},
      {"id":"test","type":"CONDITION","config":{"field":"pass","equals":true}},
      {"id":"left","type":"DELAY","config":{"ms":1}},
      {"id":"right","type":"TRANSFORM","config":{"field":"k","value":"yes"}}],
      "edges":[{"source":"left","target":"join"},{"source":"right","target":"join"},
      {"source":"test","target":"left","branch":true},{"source":"test","target":"right","branch":false}]}
      """;

    @Test void topologyBranchesAndJoin() {
        var graph=Graph.parse(json,dag);
        assertEquals(List.of("test","left","right","join"),graph.order().stream().map(Graph.Node::id).toList());
        var states=Map.of("test","SUCCEEDED","left","SUCCEEDED","right","SKIPPED");
        Map<String,Object> result=Map.of("test",true);
        assertEquals(List.of("test"),graph.active("left",states,result));
        assertTrue(graph.active("right",states,result).isEmpty());
        assertEquals(List.of("left"),graph.active("join",states,result));
    }

    @Test void rejectCyclesMalformedOutputAndUnknownTypes() {
        for (String invalid : List.of(dag.replace("\"target\":\"join\"","\"target\":\"test\""),
                dag.replace("WEBHOOK","SHELL"),dag.replace("\"branch\":false","\"branch\":\"false\""),
                dag.replace("\"source\":\"test\"","\"source\":\"missing\""),dag.replace("\"ms\":1","\"ms\":-1"),"{}")) {
            assertThrows(IllegalArgumentException.class,()->Graph.parse(json,invalid));
        }
    }

    @Test void rejectPrivateDestinationsBeforeSecrets() throws Exception {
        var access=mock(Access.class);
        var nodes=new Nodes(json,access,null,null,List.of("api.github.com"));
        assertThrows(IllegalArgumentException.class,()->nodes.execute(UUID.randomUUID(),"k","HTTP",
            Map.of("url","https://127.0.0.1/","credential","billing"),Map.of()));
        verifyNoInteractions(access);
        for(String ip:List.of("127.0.0.1","169.254.169.254","172.17.0.2","10.0.0.2","::1","100.96.0.1","192.168.9.2"))
            assertFalse(Nodes.external(InetAddress.getByName(ip)));
        assertTrue(Nodes.external(InetAddress.getByName("1.1.1.1")));
        assertEquals(Map.of("access_token","[redacted]"),Nodes.redact(Map.of("access_token","abc")));
    }

    @Test void reflectedEscapedSecretsAndWorkerModeAreRejected() {
        String secret="quote\"and\\slash";
        assertTrue(Nodes.containsSecret(Map.of("safe",List.of("prefix"+secret)),secret));
        assertTrue(Nodes.containsSecret(Map.of(secret,"value"),secret));
        assertFalse(Nodes.containsSecret(Map.of("safe","ordinary"),secret));
        var triggers=new Triggers(null,null,null,mock(org.springframework.jdbc.core.JdbcTemplate.class),json);
        triggers.mode="worker";
        triggers.tick();
        verifyNoInteractions(triggers.db);
    }

    @Test void transformsAndNestedLookup() throws Exception {
        var nodes=new Nodes(json,null,null,null,List.of());
        var id=UUID.randomUUID();
        var data=nodes.execute(id,"k","TRANSFORM",Map.of("field","items","value",List.of(4,7)),Map.of());
        assertEquals(7,nodes.execute(id,"k","JSON",Map.of("field","items.1"),data));
        assertEquals(true,nodes.execute(id,"k","CONDITION",Map.of("field","items.0","equals",4),data));
    }
}
