package grid;

import java.util.*;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import com.fasterxml.jackson.databind.ObjectMapper;

@Service
class Intelligence {
    private final ObjectProvider<ChatModel> models;
    private final boolean enabled;
    private final ObjectMapper json;
    Intelligence(ObjectProvider<ChatModel> models,@Value("${GRID_AI_KEY:}") String key,ObjectMapper json){
        this.models=models; this.enabled=!key.isBlank(); this.json=json;
    }
    private String ask(String prompt){
        if(!enabled)return null;
        try {return models.getObject().call(prompt);}
        catch(RuntimeException unavailable){return null;}
    }
    String text(String prompt){
        if(prompt==null || prompt.length()>16000)throw new IllegalArgumentException("Invalid prompt");
        String answer=ask(prompt);
        if(answer!=null&&!answer.isBlank())return answer;
        if(prompt.startsWith("Diagnose")){
            String failure=prompt.toLowerCase(Locale.ROOT);
            if(failure.contains("http"))return "Offline diagnosis: check the HTTPS host allowlist, response code and scoped credential.";
            if(failure.contains("email"))return "Offline diagnosis: check the recipient, SMTP host and mail authentication.";
            return "Offline diagnosis: inspect the first failed task, check upstream fields and retry only after reviewing side effects.";
        }
        return "Offline excerpt: "+prompt.substring(0,Math.min(300,prompt.length()));
    }
    String draft(String prompt){
        if(prompt==null||prompt.isBlank()||prompt.length()>2000)throw new IllegalArgumentException("Invalid prompt");
        String result=ask("""
            Return ONLY JSON {nodes:[{id,type,x,y,config}],edges:[{source,target,branch?}]}.
            Use string IDs, numeric coordinates, optional boolean branch only after CONDITION.
            Allowed types and config: HTTP {url}, WEBHOOK {}, TRANSFORM {field,value}, JSON {field},
            CONDITION {field,equals}, DELAY {ms}, AI {prompt}, EMAIL {to,subject}.
            Never supply secrets or credentials. Build a DAG for this request:
            """+prompt);
        if(result!=null && !result.isBlank())return result;
        String lower=prompt.toLowerCase(Locale.ROOT);
        var nodes=new ArrayList<Map<String,Object>>();
        var edges=new ArrayList<Map<String,String>>();
        if(lower.contains("weather"))add(nodes,"HTTP",Map.of("url","https://api.open-meteo.com/v1/forecast?latitude=30.34&longitude=76.38&current=temperature_2m"));
        else add(nodes,"WEBHOOK",Map.of());
        if(lower.contains("delay")||lower.contains("wait"))add(nodes,"DELAY",Map.of("ms",1000));
        if(lower.contains("summar"))add(nodes,"AI",Map.of("prompt","Summarize the input in two sentences"));
        else add(nodes,"TRANSFORM",Map.of("field","processed","value","yes"));
        if(lower.contains("mail"))add(nodes,"EMAIL",Map.of("to","review@example.com","subject","Workflow update"));
        for(int i=1;i<nodes.size();i++)edges.add(Map.of("source","n"+i,"target","n"+(i+1)));
        try{return json.writeValueAsString(Map.of("nodes",nodes,"edges",edges));}
        catch(Exception e){throw new IllegalStateException(e);}
    }
    private void add(List<Map<String,Object>> nodes,String type,Map<String,Object> config){
        nodes.add(Map.of("id","n"+(nodes.size()+1),"type",type,"config",config,"x",60+nodes.size()*270,"y",120));
    }
}
