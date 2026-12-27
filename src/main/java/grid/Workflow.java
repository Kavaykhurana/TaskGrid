package grid;

import jakarta.persistence.*;
import lombok.Getter;
import java.util.*;
import java.time.Instant;
import org.springframework.data.jpa.repository.JpaRepository;

@Entity @Table(name="workflows") @Getter
class Workflow {
    @Id UUID id;
    UUID workspace, hook;
    String name, definition, cron;
    Instant nextAt;
    @Version Integer version;
    boolean deleted;
}

interface Workflows extends JpaRepository<Workflow,UUID> {
    List<Workflow> findByWorkspaceAndDeletedFalseOrderByName(UUID workspace);
    Optional<Workflow> findByWorkspaceAndIdAndDeletedFalse(UUID workspace,UUID id);
    Optional<Workflow> findByHookAndDeletedFalse(UUID hook);
}
