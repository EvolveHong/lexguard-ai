package com.lexguard.ai.qa;

import com.lexguard.common.security.PoliceContextHolder;
import com.lexguard.common.security.PolicePrincipal;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.metadata.ToolMetadata;
import org.springframework.lang.NonNull;

public class JwtScopedToolCallback implements ToolCallback {

    public static final String CTX_JWT = "jwt";
    public static final String CTX_PRINCIPAL = "principal";

    private final ToolCallback delegate;

    public JwtScopedToolCallback(ToolCallback delegate) {
        this.delegate = delegate;
    }

    @Override
    @NonNull
    public ToolDefinition getToolDefinition() {
        return delegate.getToolDefinition();
    }

    @Override
    @NonNull
    public ToolMetadata getToolMetadata() {
        return delegate.getToolMetadata();
    }

    @Override
    @NonNull
    public String call(@NonNull String toolInput) {
        return delegate.call(toolInput);
    }

    @Override
    @NonNull
    public String call(@NonNull String toolInput, ToolContext toolContext) {
        String jwt = null;
        PolicePrincipal principal = null;
        if (toolContext != null && toolContext.getContext() != null) {
            Object jwtObj = toolContext.getContext().get(CTX_JWT);
            Object prinObj = toolContext.getContext().get(CTX_PRINCIPAL);
            if (jwtObj != null) {
                jwt = jwtObj.toString();
            }
            if (prinObj instanceof PolicePrincipal p) {
                principal = p;
            }
        }
        try {
            if (jwt != null && !jwt.isBlank()) {
                PoliceContextHolder.set(principal, jwt);
            }
            return delegate.call(toolInput, toolContext);
        } finally {
            PoliceContextHolder.clear();
        }
    }
}
