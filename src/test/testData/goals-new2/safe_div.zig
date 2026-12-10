const std = @import("std");

pub fn safeDiv(a: i32, b: i32) !i32 {
    // goal: a divided by b (rounded toward zero); error.DivisionByZero when b is 0, like Ruby raising ZeroDivisionError
}

test "safeDiv" {
    try std.testing.expectEqual(3, try safeDiv(7, 2));
    try std.testing.expectError(error.DivisionByZero, safeDiv(1, 0));
}
// ---- hidden from the model
test "safeDiv more" {
    try std.testing.expectEqual(-3, try safeDiv(-7, 2));
    try std.testing.expectEqual(0, try safeDiv(0, 5));
}
