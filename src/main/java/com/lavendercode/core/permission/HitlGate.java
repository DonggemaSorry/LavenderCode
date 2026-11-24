package com.lavendercode.core.permission;

import java.util.function.BooleanSupplier;

public interface HitlGate {
    HitlChoice awaitDecision(HitlRequest request, BooleanSupplier isCancelled);
}
