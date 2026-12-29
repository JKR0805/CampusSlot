package com.campusslot.resource;

import com.campusslot.auth.Role;

import java.util.EnumSet;
import java.util.Set;

public final class RolePermissions {

    private static final Set<ResourceType> STUDENT_BOOKABLE =
            Set.copyOf(EnumSet.of(ResourceType.LAB_SEAT));
    private static final Set<ResourceType> ROOM_BOOKABLE =
            Set.copyOf(EnumSet.of(ResourceType.CLASSROOM, ResourceType.SEMINAR_HALL, ResourceType.LAB));

    private RolePermissions() {}

    public static Set<ResourceType> bookableTypesFor(Role role) {
        return switch (role) {
            case STUDENT -> STUDENT_BOOKABLE;
            case CLUB_REP, FACULTY, LAB_INCHARGE, ADMIN -> ROOM_BOOKABLE;
            case SECURITY -> Set.of();
        };
    }

    public static boolean canBook(Role role, ResourceType type) {
        return bookableTypesFor(role).contains(type);
    }

    /** Only lab in-charges (for their own labs) and admins approve; faculty and club reps never do. */
    public static boolean canApprove(Role role) {
        return role == Role.LAB_INCHARGE || role == Role.ADMIN;
    }

    public static boolean canPreempt(Role role) {
        return role == Role.LAB_INCHARGE || role == Role.ADMIN;
    }

    public static boolean canInspectAndVerify(Role role) {
        return role == Role.SECURITY || role == Role.ADMIN;
    }
}
