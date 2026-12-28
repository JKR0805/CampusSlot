package com.campusslot.resource;

import com.campusslot.auth.Role;

import java.util.EnumSet;
import java.util.Set;

public final class RolePermissions {

    private static final Set<ResourceType> STUDENT_BOOKABLE =
            Set.copyOf(EnumSet.of(ResourceType.LAB_SEAT, ResourceType.STUDY_ROOM));
    private static final Set<ResourceType> ROOM_BOOKABLE =
            Set.copyOf(EnumSet.of(ResourceType.CLASSROOM, ResourceType.SEMINAR_HALL, ResourceType.LAB, ResourceType.STUDY_ROOM));
    private static final Set<ResourceType> ALL_BOOKABLE =
            Set.copyOf(EnumSet.allOf(ResourceType.class));

    private RolePermissions() {}

    public static Set<ResourceType> bookableTypesFor(Role role) {
        return switch (role) {
            case STUDENT -> STUDENT_BOOKABLE;
            case CLUB_LEAD, FACULTY -> ROOM_BOOKABLE;
            case SECURITY -> Set.of();
            case ADMIN -> ALL_BOOKABLE;
        };
    }

    public static boolean canBook(Role role, ResourceType type) {
        return bookableTypesFor(role).contains(type);
    }

    public static boolean canApprove(Role role) {
        return role == Role.FACULTY || role == Role.ADMIN;
    }

    public static boolean canPreempt(Role role) {
        return role == Role.FACULTY || role == Role.ADMIN;
    }

    public static boolean canInspectAndVerify(Role role) {
        return role == Role.SECURITY || role == Role.ADMIN;
    }
}
