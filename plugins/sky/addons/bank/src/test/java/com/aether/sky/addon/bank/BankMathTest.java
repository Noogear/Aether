package com.aether.sky.addon.bank;

import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class BankMathTest {
    @Test void weightedSharesIgnoreDebtAndConserveMinorUnits() {
        var a = new BankMath.Share(UUID.randomUUID(), Long.MAX_VALUE);
        var b = new BankMath.Share(UUID.randomUUID(), Long.MIN_VALUE);
        var c = new BankMath.Share(UUID.randomUUID(), Long.MAX_VALUE);
        var result = BankMath.split(Long.MAX_VALUE, List.of(a, b, c));
        assertEquals(2, result.size());
        assertEquals(Long.MAX_VALUE, Math.addExact(result.getFirst().amount(), result.getLast().amount()));
        assertThrows(IllegalStateException.class, () -> BankMath.split(1, List.of(b)));
        assertEquals(50, BankMath.portion(1000, 50000));
    }
}
