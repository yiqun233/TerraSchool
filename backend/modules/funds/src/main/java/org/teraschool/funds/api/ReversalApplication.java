package org.teraschool.funds.api;

import java.util.UUID;

public record ReversalApplication(UUID requestId, String reason, String proof) {}
