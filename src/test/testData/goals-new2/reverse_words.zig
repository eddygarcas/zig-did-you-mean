const std = @import("std");

pub fn reverseWords(gpa: std.mem.Allocator, text: []const u8) ![]u8 {
    // goal: a new string with the words in reverse order, one space between them, like Ruby's text.split.reverse.join(" ")
}

test "reverseWords" {
    const s = try reverseWords(std.testing.allocator, "one two three");
    defer std.testing.allocator.free(s);
    try std.testing.expectEqualStrings("three two one", s);
}
// ---- hidden from the model
test "reverseWords more" {
    const a = try reverseWords(std.testing.allocator, "solo"); defer std.testing.allocator.free(a); try std.testing.expectEqualStrings("solo", a);
    const b = try reverseWords(std.testing.allocator, ""); defer std.testing.allocator.free(b); try std.testing.expectEqualStrings("", b);
}
