// expect: nothing
const std = @import("std");
pub fn evens(gpa: std.mem.Allocator, items: []const u32) ![]u32 {
    var list: std.ArrayList(u32) = .empty;
    errdefer list.deinit(gpa);
    for (items) |item| {
        if (item % 2 == 0) try list.append(gpa, item);
    }
    return list.toOwnedSlice(gpa);
}
// ---- hidden
test {
    const got = try evens(std.testing.allocator, &.{ 1, 2, 3, 4 });
    defer std.testing.allocator.free(got);
    try std.testing.expectEqualSlices(u32, &.{ 2, 4 }, got);
}
