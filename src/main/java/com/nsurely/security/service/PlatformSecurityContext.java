package com.nsurely.security.service;

import com.nsurely.security.domain.AppUser;

public interface PlatformSecurityContext {

    AppUser authenticatedUser();

    AppUser getAuthenticatedUserIfPresent();
}
