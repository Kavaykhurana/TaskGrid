package grid;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.*;

record Graph(List<Node> order, Map<String,List<Edge>> incoming) {
    record Node(String id, String type, Map<String,Object> config) {
        int priority() { return (int) config.getOrDefault("priority", 0); }
    }
    record Edge(String source, String target, Boolean branch) {}

    static Graph parse(ObjectMapper mapper, String json) {
        try {
            if (json.length() > 262144) throw new IllegalArgumentException("Definition too large");
            var root = mapper.readTree(json);
            var nodes = root.path("nodes");
            var edges = root.path("edges");
            if (!nodes.isArray() || nodes.isEmpty() || nodes.size()>64 || !edges.isArray() || edges.size()>128)
                throw new IllegalArgumentException("Expected 1–64 nodes and up to 128 edges");
            Map<String,Node> indexed = new LinkedHashMap<>();
            Map<String,List<Edge>> incoming = new HashMap<>();
            for (var n : nodes) {
                String id = n.path("id").textValue();
                String type = n.path("type").textValue();
                if (id==null || !id.matches("[A-Za-z0-9_-]{1,80}") || type==null || !n.path("config").isObject())
                    throw new IllegalArgumentException("Invalid node");
                Node node = new Node(id, type, mapper.convertValue(n.get("config"), new com.fasterxml.jackson.core.type.TypeReference<>() {}));
                Nodes.validate(type,node.config());
                if (indexed.put(id,node)!=null) throw new IllegalArgumentException("Duplicate node");
                incoming.put(id,new ArrayList<>());
            }
            for (var e : edges) {
                String from = e.path("source").textValue(), to = e.path("target").textValue();
                var source = indexed.get(from);
                if (source==null || !indexed.containsKey(to) ||
                    incoming.get(to).stream().anyMatch(link->link.source().equals(from)))
                    throw new IllegalArgumentException("Unknown or duplicate edge");
                Boolean branch = null;
                if (e.hasNonNull("branch")) {
                    if (!source.type().equals("CONDITION") || !e.get("branch").isBoolean())
                        throw new IllegalArgumentException("Branches require boolean labels on a condition");
                    branch = e.get("branch").booleanValue();
                }
                incoming.get(to).add(new Edge(from,to,branch));
            }
            List<Node> order = new ArrayList<>();
            while (!indexed.isEmpty()) {
                List<Node> ready = indexed.values().stream()
                    .filter(n -> incoming.get(n.id()).stream().noneMatch(e -> indexed.containsKey(e.source())))
                    .toList();
                if (ready.isEmpty()) throw new IllegalArgumentException("Workflow contains a cycle");
                order.addAll(ready);
                ready.forEach(n -> indexed.remove(n.id()));
            }
            return new Graph(order,incoming);
        } catch (com.fasterxml.jackson.core.JsonProcessingException ex) {
            throw new IllegalArgumentException("Invalid workflow JSON");
        }
    }

    // Edges from inactive branches disappear at joins. Empty joins propagate the skip.
    List<String> active(String id, Map<String,String> status, Map<String,Object> outputs) {
        return incoming.get(id).stream().filter(e -> "SUCCEEDED".equals(status.get(e.source())))
            .filter(e -> e.branch()==null || e.branch().equals(outputs.get(e.source())))
            .map(Edge::source).toList();
    }
}
