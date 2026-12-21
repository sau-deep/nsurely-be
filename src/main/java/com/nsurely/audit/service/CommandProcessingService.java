package com.nsurely.audit.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nsurely.audit.domain.CommandSource;
import com.nsurely.audit.domain.CommandStatus;
import com.nsurely.audit.exception.AwaitingApprovalException;
import com.nsurely.audit.exception.IdempotencyConflictException;
import com.nsurely.audit.repository.CommandSourceRepository;
import com.nsurely.audit.service.CommandPayloadSanitizer.SanitizeResult;
import com.nsurely.common.exception.CommandFailedException;
import com.nsurely.common.exception.NotFoundException;
import com.nsurely.controls.StaffAlertService;
import com.nsurely.security.domain.AppUser;
import com.nsurely.security.exception.NoAuthorizationException;
import com.nsurely.security.service.PlatformSecurityContext;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceException;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import org.hibernate.exception.ConstraintViolationException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class CommandProcessingService {

    private static final Logger log = LoggerFactory.getLogger(CommandProcessingService.class);

    private final PlatformSecurityContext security;
    private final CommandSourceRepository commands;
    private final CommandSourceWriter writer;
    private final CommandHandlerRegistry handlers;
    private final MakerCheckerPolicy makerChecker;
    private final CommandPayloadSanitizer sanitizer;
    private final ObjectMapper mapper;
    private final EntityManager entityManager;
    private final com.nsurely.audit.evidence.EvidenceChain evidence;
    private final StaffAlertService alerts;

    public CommandProcessingService(
            PlatformSecurityContext security,
            CommandSourceRepository commands,
            CommandSourceWriter writer,
            CommandHandlerRegistry handlers,
            MakerCheckerPolicy makerChecker,
            CommandPayloadSanitizer sanitizer,
            ObjectMapper mapper,
            EntityManager entityManager,
            com.nsurely.audit.evidence.EvidenceChain evidence,
            StaffAlertService alerts) {
        this.evidence = evidence;
        this.alerts = alerts;
        this.security = security;
        this.commands = commands;
        this.writer = writer;
        this.handlers = handlers;
        this.makerChecker = makerChecker;
        this.sanitizer = sanitizer;
        this.mapper = mapper;
        this.entityManager = entityManager;
    }

    // READ_COMMITTED so this transaction can see the command row inserted by saveNew
    // (REQUIRES_NEW). MySQL's default REPEATABLE READ hides that committed insert and
    // the later status update fails as a stale row.
    @Transactional(rollbackFor = Exception.class, isolation = Isolation.READ_COMMITTED)
    public CommandOutcome execute(CommandRequest request) {
        AppUser user = security.authenticatedUser();
        String action = normalizeToken(request.actionName(), "actionName");
        String entity = normalizeToken(request.entityName(), "entityName");
        user.validateHasPermissionTo(action + "_" + entity);

        String idempotencyKey = normalizeIdempotencyKey(request.idempotencyKey());
        String originalJson = request.json() == null || request.json().isBlank() ? "{}" : request.json();
        SanitizeResult sanitized = sanitizer.sanitize(originalJson);

        String requestHash = sanitizer.fingerprint(action, entity, request.resourceId(), originalJson);

        Optional<CommandSource> existing = findExisting(user.getId(), action, entity, idempotencyKey);
        CommandSource audit;
        if (existing.isPresent()) {
            CommandSource prior = existing.get();
            // NS-API-002: a reused key must carry the same request. Only an explicit retry of a command that failed
            // (and so changed nothing) may send a corrected request under its key.
            boolean retryingFailure = request.idempotencyRetry()
                    && (CommandStatus.ERROR.equals(prior.getStatus()) || CommandStatus.REJECTED.equals(prior.getStatus()));
            if (!retryingFailure && prior.getRequestHash() != null && !prior.getRequestHash().equals(requestHash)) {
                throw new IdempotencyConflictException(prior.getId(), prior.getStatus(),
                        "This Idempotency-Key was already used for a different request", null);
            }
            CommandOutcome replay = existingOutcome(prior, request.idempotencyRetry());
            if (replay != null) {
                return replay;
            }
            detach(prior);
            prior.reopenForRetry(
                    sanitized.json(), request.resourceId(), OffsetDateTime.now(ZoneOffset.UTC));
            prior.setRequestHash(requestHash);
            audit = writer.saveNew(prior);
        } else {
            CommandSource created = new CommandSource();
            created.setActionName(action);
            created.setEntityName(entity);
            created.setResourceId(request.resourceId());
            created.setCommandAsJson(sanitized.json());
            created.setMakerId(user.getId());
            created.setMadeOn(OffsetDateTime.now(ZoneOffset.UTC));
            created.setIdempotencyKey(idempotencyKey);
            created.setRequestHash(idempotencyKey == null ? null : requestHash);
            created.setStatus(CommandStatus.UNDER_PROCESSING);
            audit = writer.saveNew(created);
        }

        boolean needsChecker = makerChecker.requiresChecker(user, entity, action, request.resourceId());
        CommandRequest normalized = new CommandRequest(
                action,
                entity,
                request.resourceId(),
                originalJson,
                idempotencyKey,
                request.idempotencyRetry());
        String bootstrapNote = null;

        try {
            CommandHandler handler = handlers.get(entity, action);
            if (needsChecker && !handler.needsChecker(normalized)) {
                needsChecker = false;
            }
            if (needsChecker && makerChecker.isSoleCheckerBootstrap(user, action + "_" + entity)) {
                // Nobody else could approve it yet: the first administrator creating the second (D-03).
                needsChecker = false;
                bootstrapNote = "Applied without a second approver because nobody else could approve it yet";
            }
            String prepared = handler.prepare(normalized, needsChecker);
            if (prepared != null && !prepared.equals(normalized.json())) {
                normalized = new CommandRequest(action, entity, request.resourceId(), prepared, idempotencyKey,
                        request.idempotencyRetry());
                sanitized = sanitizer.sanitize(prepared);
                audit.setCommandAsJson(sanitized.json());
            }
            if (needsChecker && sanitized.secretsRedacted()) {
                throw new IllegalArgumentException("Commands that contain secrets cannot be sent for approval");
            }
            CommandResult result = handler.handle(normalized);
            entityManager.flush();
            if (needsChecker) {
                audit.markAwaitingApproval();
                // The change itself is rolled back until approved, so this evidence is written on its own.
                evidence.recordNow(user.getUsername(), "Requested " + action + "_" + entity, entity,
                        request.resourceId() == null ? null : String.valueOf(request.resourceId()),
                        "Command " + audit.getId() + " awaits a checker");
                if (sanitized.truncated()) {
                    audit.setResultJson(truncationNote(sanitized));
                }
                writer.saveNew(audit);
                throw new AwaitingApprovalException(audit.getId());
            }
            String resultJson = withTruncation(result.json(), sanitized);
            audit.markProcessed(result.resourceId(), resultJson);
            String ref = result.resourceId() == null ? null : String.valueOf(result.resourceId());
            evidence.record(user.getUsername(), action + "_" + entity, entity, ref,
                    "Command " + audit.getId() + (bootstrapNote == null ? "" : ". " + bootstrapNote));
            if (bootstrapNote != null) {
                alerts.raise("SOLE_CHECKER_BOOTSTRAP", "READ_AUDIT", action + "_" + entity + " applied without a checker",
                        user.getUsername() + " ran " + action + "_" + entity + (ref == null ? "" : " #" + ref)
                                + " alone: no other user holds CHECKER_" + action + "_" + entity + " yet.",
                        "SOLE_CHECKER_BOOTSTRAP:" + audit.getId(), user.getUsername());
            }
            writer.saveSame(audit);
            return new CommandOutcome(audit.getId(), result.resourceId(), CommandStatus.PROCESSED, resultJson, false);
        } catch (AwaitingApprovalException ex) {
            throw ex;
        } catch (NotFoundException ex) {
            recordFailure(audit, 404, ex.getMessage());
            throw new CommandFailedException(404, audit.getId(), ex.getMessage());
        } catch (NoAuthorizationException ex) {
            recordFailure(audit, 403, ex.getMessage());
            throw new CommandFailedException(403, audit.getId(), ex.getMessage());
        } catch (IllegalArgumentException ex) {
            // A business rule refused the command (NS-API-001).
            recordFailure(audit, 422, ex.getMessage());
            throw new CommandFailedException(422, audit.getId(), ex.getMessage());
        } catch (com.nsurely.common.exception.ConflictException ex) {
            recordFailure(audit, 409, ex.getMessage());
            throw new CommandFailedException(409, audit.getId(), ex.getMessage());
        } catch (DataIntegrityViolationException ex) {
            recordFailure(audit, 409, "Duplicate or invalid reference");
            throw new CommandFailedException(409, audit.getId(), "Duplicate or invalid reference");
        } catch (PersistenceException ex) {
            if (isConstraintViolation(ex)) {
                recordFailure(audit, 409, "Duplicate or invalid reference");
                throw new CommandFailedException(409, audit.getId(), "Duplicate or invalid reference");
            }
            log.warn("Command {} failed", audit.getId(), ex);
            recordFailure(audit, 500, ex.getMessage() == null ? "Unexpected error" : ex.getMessage());
            throw new CommandFailedException(500, audit.getId(), "Unexpected error");
        } catch (RuntimeException ex) {
            log.warn("Command {} failed", audit.getId(), ex);
            recordFailure(audit, 500, ex.getMessage() == null ? "Unexpected error" : ex.getMessage());
            throw new CommandFailedException(500, audit.getId(), "Unexpected error");
        }
    }

    private CommandOutcome existingOutcome(CommandSource prior, boolean retry) {
        return switch (prior.getStatus()) {
            case CommandStatus.PROCESSED -> new CommandOutcome(
                    prior.getId(), prior.getResourceId(), prior.getStatus(), prior.getResultJson(), true);
            case CommandStatus.AWAITING_APPROVAL -> throw new AwaitingApprovalException(prior.getId());
            case CommandStatus.UNDER_PROCESSING -> throw new IdempotencyConflictException(
                    prior.getId(), prior.getStatus(), "Command is still running", prior.getResultJson());
            case CommandStatus.ERROR, CommandStatus.REJECTED -> {
                if (retry) {
                    yield null;
                }
                String message = CommandStatus.REJECTED.equals(prior.getStatus())
                        ? "Command was rejected"
                        : "Command previously failed";
                throw new IdempotencyConflictException(prior.getId(), prior.getStatus(), message, prior.getResultJson());
            }
            default -> throw new IdempotencyConflictException(
                    prior.getId(), prior.getStatus(), "Command already exists", prior.getResultJson());
        };
    }

    private Optional<CommandSource> findExisting(Long makerId, String action, String entity, String idempotencyKey) {
        if (idempotencyKey == null) {
            return Optional.empty();
        }
        return commands.findByMakerIdAndActionNameAndEntityNameAndIdempotencyKey(makerId, action, entity,
                idempotencyKey);
    }

    private void recordFailure(CommandSource audit, int status, String message) {
        detach(audit);
        if (CommandStatus.PROCESSED.equals(audit.getStatus())) {
            audit.setStatus(CommandStatus.UNDER_PROCESSING);
        }
        String safe = message == null || message.isBlank() ? "Unexpected error" : message;
        if (safe.length() > 2000) {
            safe = safe.substring(0, 2000);
        }
        try {
            audit.markError(status, mapper.writeValueAsString(Map.of("message", safe)));
        } catch (JsonProcessingException ex) {
            audit.markError(status, "{\"message\":\"Unexpected error\"}");
        }
        writer.saveNew(audit);
    }

    private boolean isConstraintViolation(Throwable ex) {
        while (ex != null) {
            if (ex instanceof ConstraintViolationException || ex instanceof DataIntegrityViolationException) {
                return true;
            }
            ex = ex.getCause();
        }
        return false;
    }

    private void detach(CommandSource audit) {
        try {
            if (entityManager.contains(audit)) {
                entityManager.detach(audit);
            }
        } catch (RuntimeException ex) {
            log.debug("Could not detach command {}", audit.getId(), ex);
        }
    }

    private String withTruncation(String resultJson, SanitizeResult sanitized) {
        if (!sanitized.truncated()) {
            return resultJson;
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("note", "command payload truncated");
        body.put("sha256", sanitized.sha256());
        body.put("result", resultJson == null ? "" : resultJson);
        return write(body);
    }

    private String truncationNote(SanitizeResult sanitized) {
        return write(Map.of("note", "command payload truncated", "sha256", sanitized.sha256()));
    }

    private String write(Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (JsonProcessingException ex) {
            return "{\"note\":\"command payload truncated\"}";
        }
    }

    private String normalizeToken(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " is required");
        }
        return value.trim().toUpperCase();
    }

    private String normalizeIdempotencyKey(String key) {
        if (key == null || key.isBlank()) {
            return null;
        }
        String trimmed = key.trim();
        if (trimmed.length() > 64) {
            throw new IllegalArgumentException("Idempotency-Key must be at most 64 characters");
        }
        return trimmed;
    }
}
