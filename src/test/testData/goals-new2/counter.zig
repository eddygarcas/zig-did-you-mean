const std = @import("std");

const Counter = struct {
    count: u32 = 0,

    pub fn add(self: *Counter, n: u32) void {
        // goal: add n to the counter's count, like Ruby's @count += n
    }
};

test "add" {
    var c = Counter{};
    c.add(2);
    c.add(3);
    try std.testing.expectEqual(5, c.count);
}
// ---- hidden from the model
test "add more" {
    var c = Counter{ .count = 10 };
    c.add(0);
    try std.testing.expectEqual(10, c.count);
}
