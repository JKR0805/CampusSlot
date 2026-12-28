package com.campusslot.timetable;

import com.campusslot.auth.AuthenticatedUser;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

@RestController
@RequestMapping("/api/v1/admin/timetables")
@PreAuthorize("hasRole('ADMIN')")
public class TimetableController {

    private final TimetableImportService timetableImportService;

    public TimetableController(TimetableImportService timetableImportService) {
        this.timetableImportService = timetableImportService;
    }

    @PostMapping(value = "/import", consumes = {MediaType.APPLICATION_XML_VALUE, MediaType.TEXT_XML_VALUE})
    public ResponseEntity<TimetableImportService.TimetableImportResponse> importTimetable(
            @AuthenticationPrincipal AuthenticatedUser admin,
            @RequestBody byte[] xmlBytes
    ) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(timetableImportService.importTimetable(admin, xmlBytes));
    }

    @DeleteMapping("/{importBatchId}")
    public TimetableImportService.TimetableCancelResponse cancelBatch(
            @AuthenticationPrincipal AuthenticatedUser admin,
            @PathVariable UUID importBatchId
    ) {
        return timetableImportService.cancelBatch(admin, importBatchId);
    }
}
