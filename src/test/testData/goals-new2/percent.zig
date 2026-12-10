const std = @import("std");

pub fn percent(part: u32, total: u32) f64 {
    // goal: part as a percentage of total, like 1 of 4 is 25.0; 0 when total is 0
}

test "percent" {
    try std.testing.expectEqual(25.0, percent(1, 4));
}
// ---- hidden from the model
test "percent more" {
    try std.testing.expectEqual(0.0, percent(3, 0));
    try std.testing.expectEqual(100.0, percent(5, 5));
}
