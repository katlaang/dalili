package dalili.com.base.repository.safety;

import dalili.com.base.domain.safety.SafetyAlert;
import dalili.com.base.domain.safety.SafetyAlert.AlertStatus;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.UUID;

public interface SafetyAlertRepository extends JpaRepository<SafetyAlert, UUID> {

    List<SafetyAlert> findTop200ByStatusOrderByCreatedAtDesc(AlertStatus status);

    List<SafetyAlert> findByQueueTicketIdOrderByCreatedAtDesc(UUID queueTicketId);

    List<SafetyAlert> findByAppointmentIdOrderByCreatedAtDesc(UUID appointmentId);
}
