const std = @import("std");

pub fn sumEven(numbers: []const i32) i32 {
    // goal: add up only the even numbers, like Ruby's numbers.select(&:even?).sum
}

test "sumEven" {
    try std.testing.expectEqual(6, sumEven(&.{ 1, 2, 3, 4 }));
}
// ---- hidden from the model
test "sumEven more" {
    try std.testing.expectEqual(0, sumEven(&.{}));
    try std.testing.expectEqual(-6, sumEven(&.{ -2, -4, -3 }));
}
