package com.bazaarready.testing;

import com.bazaarready.profile.ProfileDtos.ProfileResponse;
import com.bazaarready.profile.ProfileService;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;

import java.util.UUID;

/** Buttons on the owner's private page: start a test, and apply a suggested fix. */
@Controller
class TestController {

    private final com.bazaarready.account.OwnerAccess profiles;
    private final TestRunService tests;
    private final TechCheck techCheck;

    TestController(com.bazaarready.account.OwnerAccess profiles, TestRunService tests, TechCheck techCheck) {
        this.techCheck = techCheck;
        this.profiles = profiles;
        this.tests = tests;
    }

    @PostMapping("/owner/{ownerKey}/test")
    String start(@PathVariable UUID ownerKey,
                 @org.springframework.web.bind.annotation.RequestParam(defaultValue = "false") boolean deep) {
        ProfileResponse shop = profiles.open(ownerKey);
        tests.start(shop.id(), deep);
        return "redirect:/owner/" + ownerKey + "#tests";
    }

    /** The technical check: measurements only, no AI. Takes a few seconds. */
    @org.springframework.web.bind.annotation.GetMapping("/api/owner/{ownerKey}/tech-check")
    @org.springframework.web.bind.annotation.ResponseBody
    TechCheck.Report techCheck(@PathVariable UUID ownerKey) {
        ProfileResponse shop = profiles.open(ownerKey);
        return techCheck.run(shop.slug());
    }

    /** The changes the AI customers' results suggest, for the "Change my website" box. */
    @org.springframework.web.bind.annotation.GetMapping("/api/owner/{ownerKey}/test-fix")
    @org.springframework.web.bind.annotation.ResponseBody
    java.util.Map<String, String> fixRequest(@PathVariable UUID ownerKey) {
        ProfileResponse shop = profiles.open(ownerKey);
        return java.util.Map.of("text", tests.fixRequest(shop.id()));
    }

    @PostMapping("/owner/{ownerKey}/test/fix/{findingId}")
    String applyFix(@PathVariable UUID ownerKey, @PathVariable UUID findingId) {
        ProfileResponse shop = profiles.open(ownerKey);
        try {
            tests.applyFix(shop.id(), findingId);
        } catch (com.bazaarready.common.NotFoundException e) {
            // Already applied, or not this owner's: nothing to do, just show the page again.
        }
        return "redirect:/owner/" + ownerKey + "#tests";
    }
}
