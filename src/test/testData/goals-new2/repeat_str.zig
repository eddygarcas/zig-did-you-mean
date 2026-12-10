const std = @import("std");

pub fn repeat(gpa: std.mem.Allocator, text: []const u8, times: usize) ![]u8 {
    // goal: a new string with the text repeated that many times, like Ruby's text * times
}

test "repeat" {
    const s = try repeat(std.testing.allocator, "ab", 3);
    defer std.testing.allocator.free(s);
    try std.testing.expectEqualStrings("ababab", s);
}
// ---- hidden from the model
test "repeat more" {
    const a = try repeat(std.testing.allocator, "x", 0); defer std.testing.allocator.free(a); try std.testing.expectEqualStrings("", a);
    const b = try repeat(std.testing.allocator, "hey", 1); defer std.testing.allocator.free(b); try std.testing.expectEqualStrings("hey", b);
}
