package com.documind.user;

import com.documind.auth.AccountDisabledException;
import com.documind.auth.InvalidTokenException;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class UserService {
    private final UserRepository users;

    public UserService(UserRepository users) {
        this.users = users;
    }

    @Transactional(readOnly = true)
    public UserEntity requireActiveUser(UUID userId) {
        UserEntity user = users.findById(userId)
                .orElseThrow(() -> new InvalidTokenException("Authentication required."));
        if (!user.isActive()) {
            throw new AccountDisabledException("Account is not active.");
        }
        return user;
    }

    @Transactional(readOnly = true)
    public UserResponse getProfile(UUID userId) {
        return UserResponse.from(requireActiveUser(userId));
    }
}

