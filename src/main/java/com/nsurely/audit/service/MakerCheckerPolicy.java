package com.nsurely.audit.service;

import com.nsurely.audit.domain.CommandSource;
import com.nsurely.security.domain.AppUser;
import com.nsurely.security.domain.PermissionCode;
import com.nsurely.security.exception.NoAuthorizationException;
import com.nsurely.security.repository.AppUserRepository;
import com.nsurely.security.repository.PermissionRepository;
import java.util.Set;
import org.springframework.stereotype.Component;

/**
 * Four-eyes rules for commands. A command whose permission is marked maker-checker always waits for a checker, whoever
 * made it (only a user's own profile edit skips it). The checker needs {@code CHECKER_<code>} and is never the maker:
 * no one approves their own work, the administrator included (nsurely NS-UX-004, NS-SH10-003, AT-SH10-01).
 */
@Component
public class MakerCheckerPolicy {

    /**
     * Codes whose command may be applied without a checker while nobody but its maker could ever approve it: the
     * first administrator of a fresh installation creating the second. Once a second checker exists it never applies
     * again, and one person cannot make it apply (disabling or removing the other checkers needs their approval).
     */
    private static final Set<String> SOLE_CHECKER_BOOTSTRAP = Set.of("CREATE_USER");

    private final PermissionRepository permissions;
    private final AppUserRepository users;
    private final MakerCheckerProperties properties;

    public MakerCheckerPolicy(PermissionRepository permissions, AppUserRepository users,
            MakerCheckerProperties properties) {
        this.permissions = permissions;
        this.users = users;
        this.properties = properties;
    }

    public boolean requiresChecker(AppUser user, String entity, String action, Long resourceId) {
        String permissionCode = PermissionCode.code(action, entity);
        boolean enabled = permissions.findByCodeIgnoreCase(permissionCode)
                .map(permission -> permission.isCanMakerChecker())
                .orElse(false);
        if (!enabled) {
            return false;
        }
        return !isSelfProfile(user, entity, action, resourceId);
    }

    /**
     * Whether {@code permissionCode}'s command from {@code maker} may skip its checker because no other enabled user
     * holds {@code CHECKER_<code>} (see {@link #SOLE_CHECKER_BOOTSTRAP}).
     */
    public boolean isSoleCheckerBootstrap(AppUser maker, String permissionCode) {
        String code = permissionCode.toUpperCase();
        return properties.isSoleCheckerBootstrap()
                && SOLE_CHECKER_BOOTSTRAP.contains(code)
                && users.countOtherHolders("CHECKER_" + code, maker.getId()) == 0;
    }

    public void validateChecker(AppUser checker, CommandSource pending) {
        String required = "CHECKER_" + pending.getPermissionCode();
        if (!checker.hasPermissionTo(required)) {
            throw new NoAuthorizationException("User has no authority to: " + required);
        }
        if (!properties.isSameUserAllowed() && checker.getId().equals(pending.getMakerId())) {
            throw new NoAuthorizationException("Maker cannot check their own command");
        }
    }

    private boolean isSelfProfile(AppUser user, String entity, String action, Long resourceId) {
        return "USER".equalsIgnoreCase(entity)
                && "UPDATE".equalsIgnoreCase(action)
                && resourceId != null
                && resourceId.equals(user.getId());
    }
}
