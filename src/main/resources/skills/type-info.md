---
when: @typeInfo|no field named '[A-Z]\w*' in (?:union 'lang\.Type'|enum '@typeInfo)|\.Struct\b|\.Enum\b|\.Union\b
---
@typeInfo tags are lowercase; keywords are quoted: .int, .float, .pointer, .array, .optional, .@"struct", .@"enum", .@"union", .@"fn", .@"opaque", .error_union, .comptime_int.
Struct and enum info list fields as parallel slices: info.@"struct".field_names and .field_types (enums: .field_names and .field_values), not .fields.
Example: @typeInfo(T).Struct.fields.len -> @typeInfo(T).@"struct".field_names.len
