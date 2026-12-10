const std = @import("std");

pub fn firstWord(text: []const u8) []const u8 {
    // goal: the text up to its first space, or all of it when it has none, like Ruby's text.split.first
}

test "firstWord" {
    try std.testing.expectEqualStrings("hello", firstWord("hello world"));
}
// ---- hidden from the model
test "firstWord more" {
    try std.testing.expectEqualStrings("solo", firstWord("solo"));
    try std.testing.expectEqualStrings("", firstWord(""));
}
