package com.group.usbshield.server.auth;
import jakarta.servlet.http.*;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.security.authentication.*;
import org.springframework.security.core.*;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.csrf.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import static org.springframework.http.HttpStatus.UNAUTHORIZED;
@RestController @RequestMapping("/api/auth") @RequiredArgsConstructor
public class AdminAuthController {
    private final PasswordEncoder encoder;
    private final AdminUserRepository adminUsers;
    private final WorkspaceRepository workspaces;
    public record Login(@NotBlank String username, @NotBlank String password) {
        @Override public String toString() { return "Login[redacted]"; }
    }
    @GetMapping("/csrf") public Map<String,String> csrf(CsrfToken token){return Map.of("token",token.getToken(),"headerName",token.getHeaderName());}
    @PostMapping("/login") @org.springframework.transaction.annotation.Transactional
    public Map<String,String> login(@Valid @RequestBody Login body,HttpServletRequest request,HttpServletResponse response){
        if (!AdminPasswordPolicy.withinEncoderLimit(body.password())) {
            throw new ResponseStatusException(UNAUTHORIZED, "Invalid credentials");
        }
        // Coordinate login with password rotation so old credentials cannot race a reset.
        AdminUser user = adminUsers.lockByUsername(body.username())
                .orElseThrow(() -> new ResponseStatusException(UNAUTHORIZED,"Invalid credentials"));
        if(!encoder.matches(body.password(),user.getPasswordHash())) throw new ResponseStatusException(UNAUTHORIZED,"Invalid credentials");
        Workspace workspace = workspaces.findByOwnerAdminId(user.getId())
                .orElseThrow(() -> new ResponseStatusException(UNAUTHORIZED, "Invalid credentials"));
        var identity = new AdminIdentity(user.getId(), workspace.getId(), user.getUsername());
        if(request.getSession(false)!=null)request.changeSessionId();
        var context=SecurityContextHolder.createEmptyContext();
        context.setAuthentication(new UsernamePasswordAuthenticationToken(identity,null,
                java.util.List.of(new org.springframework.security.core.authority.SimpleGrantedAuthority("ROLE_ADMIN"))));
        SecurityContextHolder.setContext(context);
        new HttpSessionSecurityContextRepository().saveContext(context,request,response);
        request.getSession(true).setAttribute(AdminSessionVersionFilter.SESSION_VERSION,
                user.getCredentialVersion() == null ? 0L : user.getCredentialVersion());
        new HttpSessionCsrfTokenRepository().saveToken(null,request,response);
        return Map.of("username",user.getUsername());
    }
    @GetMapping("/me") public Map<String,String> me(Authentication auth){return Map.of("username",auth.getName());}
    @PostMapping("/logout") public Map<String,Boolean> logout(HttpServletRequest request){
        if(request.getSession(false)!=null)request.getSession(false).invalidate();
        SecurityContextHolder.clearContext();return Map.of("success",true);
    }
}
