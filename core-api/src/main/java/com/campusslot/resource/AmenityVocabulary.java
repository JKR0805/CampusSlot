package com.campusslot.resource;

import java.util.Collection;
import java.util.Locale;
import java.util.Set;

public final class AmenityVocabulary {

    public static final Set<String> ALLOWED = Set.of(
            "projector",
            "computers",
            "whiteboard",
            "smart_board",
            "air_conditioning",
            "video_conferencing",
            "sound_system"
    );

    private AmenityVocabulary() {}

    public static boolean isValid(String amenity) {
        return amenity != null && ALLOWED.contains(amenity.trim().toLowerCase(Locale.ROOT));
    }

    public static boolean allValid(Collection<String> amenities) {
        if (amenities == null) {
            return true;
        }
        return amenities.stream().allMatch(AmenityVocabulary::isValid);
    }

    public static String normalize(String amenity) {
        return amenity.trim().toLowerCase(Locale.ROOT);
    }
}
