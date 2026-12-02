package com.example.payment_api;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/admin/legacy-transactions")
public class AdminLegacyReconciliationController {

    private final MasterTransactionService masterTransactionService;

    public AdminLegacyReconciliationController(MasterTransactionService masterTransactionService) {
        this.masterTransactionService = masterTransactionService;
    }

    @GetMapping
    public ResponseEntity<MasterTransactionService.MasterPageResponse> listLegacyUnassigned(
            @RequestParam(value = "page", defaultValue = "0") int page,
            @RequestParam(value = "size", defaultValue = "20") int size) {
        return ResponseEntity.ok(masterTransactionService.listLegacyUnassigned(page, size));
    }

    @PostMapping("/{masterId}/assign-owner")
    public ResponseEntity<MasterTransactionService.MasterDetailDto> assignLegacyOwner(
            @PathVariable Long masterId,
            @Valid @RequestBody AssignOwnerRequest request) {
        return ResponseEntity.ok(
                masterTransactionService.assignLegacyOwner(
                        masterId,
                        request.targetUserId(),
                        request.targetOrganizationId(),
                        request.reconciliationNote()
                )
        );
    }

    public record AssignOwnerRequest(
            @NotNull Long targetUserId,
            String targetOrganizationId,
            @NotBlank String reconciliationNote
    ) {}
}
