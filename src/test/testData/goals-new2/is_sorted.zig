const std = @import("std");

pub fn isSorted(numbers: []const i32) bool {
    // goal: true if each number is at least the one before it, like Ruby's numbers == numbers.sort
}

test "isSorted" {
    try std.testing.expect(isSorted(&.{ 1, 2, 2, 5 }));
    try std.testing.expect(!isSorted(&.{ 3, 1 }));
}
// ---- hidden from the model
test "isSorted more" {
    try std.testing.expect(isSorted(&.{}));
    try std.testing.expect(isSorted(&.{7}));
    try std.testing.expect(!isSorted(&.{ 1, 3, 2 }));
}
