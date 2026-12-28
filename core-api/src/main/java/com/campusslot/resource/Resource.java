package com.campusslot.resource;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.util.ArrayList;
import java.util.List;

@Entity
@Table(name = "resources")
public class Resource {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "parent_id")
    private Resource parent;

    @Column(name = "parent_id", insertable = false, updatable = false)
    private Long parentId;

    @Column(name = "code", nullable = false, unique = true, length = 32)
    private String code;

    @Column(name = "name", nullable = false, length = 120)
    private String name;

    @Enumerated(EnumType.STRING)
    @Column(name = "resource_type", nullable = false, length = 32)
    private ResourceType resourceType;

    @Column(name = "capacity", nullable = false)
    private int capacity;

    @JdbcTypeCode(SqlTypes.ARRAY)
    @Column(name = "amenities", nullable = false, columnDefinition = "text[]")
    private List<String> amenities = new ArrayList<>();

    @Column(name = "active", nullable = false)
    private boolean active;

    protected Resource() {}

    public Resource(Resource parent, String code, String name, ResourceType resourceType, int capacity, List<String> amenities) {
        this.parent = parent;
        this.parentId = parent == null ? null : parent.getId();
        this.code = code;
        this.name = name;
        this.resourceType = resourceType;
        this.capacity = capacity;
        this.amenities = amenities == null ? new ArrayList<>() : new ArrayList<>(amenities);
        this.active = true;
    }

    public Long getId() { return id; }
    public Resource getParent() { return parent; }
    public Long getParentId() { return parentId != null ? parentId : (parent != null ? parent.getId() : null); }
    public String getCode() { return code; }
    public String getName() { return name; }
    public ResourceType getResourceType() { return resourceType; }
    public int getCapacity() { return capacity; }
    public List<String> getAmenities() { return amenities; }
    public boolean isActive() { return active; }

    public Long getLockTargetId() {
        Long pid = getParentId();
        return pid != null ? pid : id;
    }

    public void setName(String name) { this.name = name; }
    public void setCapacity(int capacity) { this.capacity = capacity; }
    public void setAmenities(List<String> amenities) { this.amenities = new ArrayList<>(amenities); }
    public void setActive(boolean active) { this.active = active; }
}
