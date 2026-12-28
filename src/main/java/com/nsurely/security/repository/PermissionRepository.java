package com.nsurely.security.repository;

import com.nsurely.security.domain.Permission;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

public interface PermissionRepository extends JpaRepository<Permission, Long> {

    Optional<Permission> findByCodeIgnoreCase(String code);

    List<Permission> findAllByOrderByGroupingAscCodeAsc();
}
