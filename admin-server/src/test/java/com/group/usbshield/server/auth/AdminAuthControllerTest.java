package com.group.usbshield.server.auth;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.web.server.ResponseStatusException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.http.HttpStatus.UNAUTHORIZED;

class AdminAuthControllerTest {
    @Test void loginRejectsPasswordsOutsideTheEncoderByteLimitBeforeLookup() {
        var encoder = mock(PasswordEncoder.class);
        var users = mock(AdminUserRepository.class);
        var workspaces = mock(WorkspaceRepository.class);
        var controller = new AdminAuthController(encoder, users, workspaces);

        var login = new AdminAuthController.Login("fixture-admin", "\u00E9".repeat(37));
        var failure = assertThrows(ResponseStatusException.class, () -> controller.login(
                login, new MockHttpServletRequest(), new MockHttpServletResponse()));

        assertEquals(UNAUTHORIZED, failure.getStatusCode());
        verifyNoInteractions(encoder, users, workspaces);
    }
}
