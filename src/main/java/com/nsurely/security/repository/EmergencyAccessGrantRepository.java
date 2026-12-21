package com.nsurely.security.repository;

import com.nsurely.security.domain.EmergencyAccessGrant;
import java.util.List;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;

public interface EmergencyAccessGrantRepository extends JpaRepository<EmergencyAccessGrant, Long> {

    @EntityGraph(attributePaths = "user")
    List<EmergencyAccessGrant> findTop200ByOrderByGrantedAtDescIdDesc();

    List<EmergencyAccessGrant> findByUserIdAndPermissionCodeAndRevokedAtIsNull(Long userId, String permissionCode);
}
