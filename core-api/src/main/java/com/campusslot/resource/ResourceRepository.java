package com.campusslot.resource;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface ResourceRepository extends JpaRepository<Resource, Long> {

    Optional<Resource> findByCode(String code);

    boolean existsByCode(String code);

    @Query("SELECT r FROM Resource r LEFT JOIN FETCH r.parent WHERE r.id = :id")
    Optional<Resource> findByIdWithParent(@Param("id") Long id);

    @Query("SELECT r FROM Resource r LEFT JOIN FETCH r.parent WHERE r.code IN :codes")
    List<Resource> findAllByCodeIn(@Param("codes") Collection<String> codes);

    @Query("SELECT r FROM Resource r LEFT JOIN FETCH r.parent WHERE r.parent.id = :parentId ORDER BY r.code ASC")
    List<Resource> findByParentId(@Param("parentId") Long parentId);

    @Query("SELECT r.id FROM Resource r WHERE r.parent.id = :parentId")
    List<Long> findChildIdsByParentId(@Param("parentId") Long parentId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT r FROM Resource r WHERE r.id IN :ids ORDER BY r.id ASC")
    List<Resource> findAllByIdInOrderByIdAscForUpdate(@Param("ids") Collection<Long> ids);

    @Modifying
    @Query("UPDATE Resource r SET r.active = false WHERE r.parent.id = :parentId AND r.active = true")
    int deactivateChildren(@Param("parentId") Long parentId);
}
