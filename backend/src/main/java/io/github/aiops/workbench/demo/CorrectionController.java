package io.github.aiops.workbench.demo;

import java.util.UUID;

import io.github.aiops.workbench.cases.CorrectionDesk;
import io.github.aiops.workbench.security.AccessControl.Identity;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

@Profile("demo")
@RestController
@RequestMapping("/api/demo/cases/corrections")
@Transactional
class CorrectionController {
    private final CorrectionDesk corrections;

    CorrectionController(CorrectionDesk corrections) {
        this.corrections = corrections;
    }

    @GetMapping
    @Transactional(isolation = Isolation.REPEATABLE_READ)
    CorrectionDesk.Board board(@AuthenticationPrincipal Identity user,
                               @RequestParam(required = false) Integer comparableOrders) {
        return corrections.board(JapanInbox.SHOP, comparableOrders);
    }

    @PostMapping("/dispatch")
    CorrectionDesk.CorrectionView dispatch(@AuthenticationPrincipal Identity user,
                                           @RequestBody CorrectionDesk.DispatchRequest req) {
        return corrections.dispatch(JapanInbox.SHOP, req);
    }

    @PostMapping("/{correctionId}/target")
    CorrectionDesk.CorrectionView updateTarget(@AuthenticationPrincipal Identity user,
                                               @PathVariable UUID correctionId,
                                               @RequestBody CorrectionDesk.TargetUpdateRequest req) {
        return corrections.updateTarget(JapanInbox.SHOP, correctionId, req);
    }

    @PostMapping("/{correctionId}/evidence")
    CorrectionDesk.CorrectionView recordEvidence(@AuthenticationPrincipal Identity user,
                                                 @PathVariable UUID correctionId,
                                                 @RequestBody CorrectionDesk.EvidenceInput req) {
        return corrections.recordEvidence(JapanInbox.SHOP, correctionId, req);
    }

    @PostMapping("/{correctionId}/close")
    CorrectionDesk.CorrectionView closeCorrection(@AuthenticationPrincipal Identity user,
                                                  @PathVariable UUID correctionId,
                                                  @RequestBody CorrectionDesk.CloseRequest req) {
        return corrections.closeCorrection(JapanInbox.SHOP, correctionId, req);
    }

    @PostMapping("/cases/{caseId}/requirements")
    CorrectionDesk.CaseClosureView addRequirement(@AuthenticationPrincipal Identity user,
                                                  @PathVariable UUID caseId,
                                                  @RequestBody CorrectionDesk.RequirementRequest req) {
        return corrections.addRequirement(JapanInbox.SHOP, caseId, req);
    }

    @PostMapping("/cases/{caseId}/requirements/{requirementId}/exclude")
    CorrectionDesk.CaseClosureView excludeRequirement(@AuthenticationPrincipal Identity user,
                                                      @PathVariable UUID caseId,
                                                      @PathVariable UUID requirementId,
                                                      @RequestBody CorrectionDesk.ExcludeRequest req) {
        return corrections.excludeRequirement(JapanInbox.SHOP, caseId, requirementId, req);
    }

    @PostMapping("/cases/{caseId}/requirements/{requirementId}/verify-misship")
    CorrectionDesk.CaseClosureView verifyMisship(@AuthenticationPrincipal Identity user,
                                                 @PathVariable UUID caseId,
                                                 @PathVariable UUID requirementId,
                                                 @RequestBody CorrectionDesk.VerifyMisshipRequest req) {
        return corrections.verifyMisship(JapanInbox.SHOP, caseId, requirementId, req);
    }

    @PostMapping("/cases/{caseId}/close")
    CorrectionDesk.CaseClosureView closeCase(@AuthenticationPrincipal Identity user,
                                             @PathVariable UUID caseId,
                                             @RequestBody CorrectionDesk.CloseRequest req) {
        return corrections.closeCase(JapanInbox.SHOP, caseId, req);
    }

    @ExceptionHandler(CorrectionDesk.Conflict.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    void conflict() {}

    @ExceptionHandler(IllegalArgumentException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    void badRequest() {}
}
