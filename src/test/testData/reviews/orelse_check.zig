// expect: change
pub fn port(configured: ?u16) u16 {
    return if (configured != null) configured.? else 8080;
}
// ---- hidden
test {
    try @import("std").testing.expectEqual(@as(u16, 80), port(80));
    try @import("std").testing.expectEqual(@as(u16, 8080), port(null));
}
