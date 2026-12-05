// expect: change
const std = @import("std");
pub fn number(text: []const u8) u32 {
    const value = if (std.fmt.parseInt(u32, text, 10)) |v| v else |_| 0;
    return value;
}
// ---- hidden
test {
    try std.testing.expectEqual(@as(u32, 42), number("42"));
    try std.testing.expectEqual(@as(u32, 0), number("x"));
}
