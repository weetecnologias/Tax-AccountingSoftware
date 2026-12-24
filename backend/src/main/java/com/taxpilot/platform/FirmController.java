package com.taxpilot.platform;

import java.util.List;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.taxpilot.platform.FirmService.CreateFirmRequest;
import com.taxpilot.platform.FirmService.FirmDto;
import com.taxpilot.platform.FirmService.UpdateFirmRequest;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

@RestController
@RequestMapping("/api/v1/platform/firms")
@PreAuthorize("hasAuthority('PLATFORM_FIRMS')")
public class FirmController {

    public record ReasonRequest(@NotBlank @Size(max = 300) String reason) {
    }

    public record ResetRequest(@NotBlank String email, @NotBlank String temporaryPassword) {
    }

    private final FirmService service;

    public FirmController(FirmService service) {
        this.service = service;
    }

    @GetMapping
    public List<FirmDto> list() {
        return service.list();
    }

    @GetMapping("/{id}")
    public FirmDto get(@PathVariable UUID id) {
        return service.get(id);
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public FirmDto create(@Valid @RequestBody CreateFirmRequest r) {
        return service.create(r);
    }

    @PutMapping("/{id}")
    public FirmDto update(@PathVariable UUID id, @Valid @RequestBody UpdateFirmRequest r) {
        return service.update(id, r);
    }

    @PostMapping("/{id}/suspend")
    public FirmDto suspend(@PathVariable UUID id, @Valid @RequestBody ReasonRequest r) {
        return service.setStatus(id, false, r.reason());
    }

    @PostMapping("/{id}/reactivate")
    public FirmDto reactivate(@PathVariable UUID id) {
        return service.setStatus(id, true, null);
    }

    @PostMapping("/{id}/reset-admin-password")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void resetAdmin(@PathVariable UUID id, @Valid @RequestBody ResetRequest r) {
        service.resetAdminPassword(id, r.email(), r.temporaryPassword());
    }
}
