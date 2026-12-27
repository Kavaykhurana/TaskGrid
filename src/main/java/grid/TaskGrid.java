package grid;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.scheduling.annotation.EnableScheduling;
import com.fasterxml.jackson.databind.ObjectMapper;

@SpringBootApplication
@EnableScheduling
public class TaskGrid {
    public static void main(String[] args) { SpringApplication.run(TaskGrid.class,args); }
    @Bean ObjectMapper mapper() { return new ObjectMapper(); }
}
