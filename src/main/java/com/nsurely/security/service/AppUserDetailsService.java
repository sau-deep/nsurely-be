package com.nsurely.security.service;

import com.nsurely.security.domain.AppUser;
import com.nsurely.security.repository.AppUserRepository;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AppUserDetailsService implements UserDetailsService {

    private final AppUserRepository users;

    public AppUserDetailsService(AppUserRepository users) {
        this.users = users;
    }

    @Override
    @Transactional(readOnly = true)
    public UserDetails loadUserByUsername(String username) {
        AppUser user = users.findByUsername(username)
                .orElseThrow(() -> new UsernameNotFoundException(username));
        // Resolve the role and emergency-grant collections before the session closes. Hibernate defers
        // eager collections until they are touched, and Spring Security reads
        // authorities only after this method returns.
        user.getAuthorities();
        return user;
    }
}
