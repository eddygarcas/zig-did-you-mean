const std = @import("std");

pub fn countChar(text: []const u8, c: u8) usize {
    // goal: how many times the character appears in the text, like Ruby's text.count(c)
}

test "countChar" {
    try std.testing.expectEqual(3, countChar("banana", 'a'));
}
// ---- hidden from the model
test "countChar more" {
    try std.testing.expectEqual(0, countChar("", 'a'));
    try std.testing.expectEqual(0, countChar("xyz", 'a'));
}
