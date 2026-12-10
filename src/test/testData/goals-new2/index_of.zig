const std = @import("std");

pub fn indexOf(numbers: []const i32, target: i32) ?usize {
    // goal: the position of the first number equal to target, or null when there is none, like Ruby's numbers.index(target)
}

test "indexOf" {
    try std.testing.expectEqual(@as(?usize, 1), indexOf(&.{ 4, 7, 7 }, 7));
}
// ---- hidden from the model
test "indexOf more" {
    try std.testing.expectEqual(@as(?usize, null), indexOf(&.{ 1, 2 }, 9));
    try std.testing.expectEqual(@as(?usize, null), indexOf(&.{}, 1));
    try std.testing.expectEqual(@as(?usize, 0), indexOf(&.{5}, 5));
}
