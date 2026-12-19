#!/usr/bin/env python3
"""Generate TypeScript and Python types for plugin protocol 3.

Reads doc/schema/protocol3/*.json (one file per method) and doc/schema/regions/*.json (region
contracts) and writes build/protocol3/zt.d.ts and build/protocol3/zt_types.pyi under the
repository root. The output is not committed. Only the standard library is used.

Usage: python3 tools/protocol3_types.py
"""

import json
import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
PROTOCOL_DIR = ROOT / "doc" / "schema" / "protocol3"
REGIONS_DIR = ROOT / "doc" / "schema" / "regions"
OUT_DIR = ROOT / "build" / "protocol3"

IDENTIFIER = re.compile(r"^[A-Za-z_][A-Za-z0-9_]*$")


def pascal(text):
    """Turns a method name, def name or region part into a type-name fragment."""
    out = []
    for word in re.split(r"[^A-Za-z0-9]+", text):
        for part in re.findall(r"[A-Z]?[a-z0-9]+|[A-Z]+(?![a-z])", word):
            out.append(part[:1].upper() + part[1:])
    return "".join(out)


class Gen:
    """Turns JSON Schema fragments into TypeScript or Python type expressions.

    Named types are emitted dependency-first into self.decls, so the output needs no forward
    references. Identical object schemas share one name.
    """

    def __init__(self, lang, defs):
        self.lang = lang
        self.defs = defs
        self.decls = []
        self.memo = {}
        self.names = set()

    # --- naming -------------------------------------------------------------

    def reserve(self, name):
        if name in self.names:
            raise ValueError(f"duplicate type name {name}")
        self.names.add(name)
        return name

    def unique(self, name):
        candidate, n = name, 2
        while candidate in self.names:
            candidate = f"{name}{n}"
            n += 1
        return self.reserve(candidate)

    @staticmethod
    def key(schema):
        return json.dumps(schema, sort_keys=True)

    # --- type expressions ----------------------------------------------------

    def any(self):
        return "unknown" if self.lang == "ts" else "Any"

    def literal(self, value):
        if self.lang == "ts":
            return json.dumps(value)
        if value is None:
            return "None"
        if isinstance(value, bool):
            return "True" if value else "False"
        return json.dumps(value)

    def union(self, parts):
        seen = []
        for part in parts:
            if part not in seen:
                seen.append(part)
        if len(seen) == 1:
            return seen[0]
        if self.lang == "ts":
            return " | ".join(seen)
        return "Union[" + ", ".join(seen) + "]"

    def enum(self, values):
        if self.lang == "ts":
            return self.union([self.literal(v) for v in values])
        literals = [self.literal(v) for v in values if v is not None]
        parts = []
        if literals:
            parts.append("Literal[" + ", ".join(literals) + "]")
        if None in values:
            parts.append("None")
        return self.union(parts)

    def ref(self, def_name):
        schema = self.defs[def_name]
        k = self.key(schema)
        if k not in self.memo:
            name = self.unique(pascal(def_name))
            self.memo[k] = name
            self.define(schema, name)
        return self.memo[k]

    def expr(self, schema, hint):
        if "$ref" in schema:
            return self.ref(schema["$ref"].split("/")[-1])
        if "const" in schema:
            return self.literal(schema["const"])
        if "enum" in schema:
            return self.enum(schema["enum"])
        for combiner in ("oneOf", "anyOf"):
            if combiner in schema:
                return self.union(
                    [self.expr(option, f"{hint}Option{i + 1}") for i, option in enumerate(schema[combiner])]
                )
        kind = schema.get("type")
        if kind is None:
            if "properties" in schema:
                return self.anon_object(schema, hint)
            return self.any()
        kinds = [kind] if isinstance(kind, str) else list(kind)
        return self.union([self.typed(k, schema, hint) for k in kinds])

    def typed(self, kind, schema, hint):
        if kind == "string":
            return "string" if self.lang == "ts" else "str"
        if kind == "integer":
            return "number" if self.lang == "ts" else "int"
        if kind == "number":
            return "number" if self.lang == "ts" else "float"
        if kind == "boolean":
            return "boolean" if self.lang == "ts" else "bool"
        if kind == "null":
            return "null" if self.lang == "ts" else "None"
        if kind == "array":
            item = self.expr(schema.get("items", {}), f"{hint}Item")
            if self.lang == "ts":
                return f"({item})[]" if " | " in item else f"{item}[]"
            return f"list[{item}]"
        if kind == "object":
            return self.object_type(schema, hint)
        raise ValueError(f"unsupported type {kind!r} at {hint}")

    def object_type(self, schema, hint):
        if "properties" in schema:
            return self.anon_object(schema, hint)
        if "patternProperties" in schema:
            values = list(schema["patternProperties"].values())
            if len(values) != 1:
                raise ValueError(f"{hint}: expected one patternProperties value type")
            return self.map_of(self.expr(values[0], f"{hint}Value"))
        extra = schema.get("additionalProperties")
        if isinstance(extra, dict) and extra:
            return self.map_of(self.expr(extra, f"{hint}Value"))
        return self.map_of(self.any())

    def map_of(self, value):
        if self.lang == "ts":
            return f"{{ [key: string]: {value} }}"
        return f"dict[str, {value}]"

    def anon_object(self, schema, hint):
        k = self.key(schema)
        if k in self.memo:
            return self.memo[k]
        name = self.unique(hint)
        self.memo[k] = name
        self.define(schema, name)
        return name

    # --- declarations ----------------------------------------------------------

    def define(self, schema, name):
        """Emits the declaration of name; object schemas become interfaces or TypedDicts."""
        kinds = schema.get("type")
        kinds = [kinds] if isinstance(kinds, str) else list(kinds or [])
        if "properties" in schema and "$ref" not in schema and (not kinds or "object" in kinds):
            rest = [k for k in kinds if k != "object"]
            if not rest:
                self.emit_object(schema, name)
                return
            # A nullable object: give the object its own name so the alias does not refer to itself.
            fields = self.unique(name + "Fields")
            self.emit_object(schema, fields)
            parts = [fields] + [self.typed(k, schema, name) for k in rest]
            self.decls.append(self.render_alias(name, self.union(parts)))
            return
        self.decls.append(self.render_alias(name, self.expr(schema, name)))

    def emit_object(self, schema, name):
        required = set(schema.get("required", []))
        members = []
        for prop, sub in schema["properties"].items():
            value = self.expr(sub, name + pascal(prop))
            members.append((prop, value, prop in required))
        self.decls.append(self.render_object(name, members))

    def render_object(self, name, members):
        if self.lang == "ts":
            lines = [f"export interface {name} {{"]
            for prop, value, required in members:
                key = prop if IDENTIFIER.match(prop) else json.dumps(prop)
                optional = "" if required else "?"
                lines.append(f"  {key}{optional}: {value};")
            lines.append("}")
            return "\n".join(lines)
        lines = [f"{name} = TypedDict("]
        lines.append(f"    {json.dumps(name)},")
        lines.append("    {")
        for prop, value, required in members:
            shown = value if required else f"NotRequired[{value}]"
            lines.append(f"        {json.dumps(prop)}: {shown},")
        lines.append("    },")
        lines.append(")")
        return "\n".join(lines)

    def render_alias(self, name, value):
        if self.lang == "ts":
            return f"export type {name} = {value};"
        return f"{name} = {value}"

    def named(self, schema, name):
        """Declares a top-level name for a protocol params or result schema."""
        k = self.key(schema)
        if k in self.memo:
            self.decls.append(self.render_alias(self.reserve(name), self.memo[k]))
            return name
        self.memo[k] = self.reserve(name)
        self.define(schema, name)
        return name


# --- region contracts -------------------------------------------------------

def region_schema(node):
    kind = node["kind"]
    simple = {
        "text": {"type": "string"},
        "integer": {"type": "integer"},
        "flag": {"type": "boolean"},
        "bytes": {"type": "string"},
        "document": {},
    }
    if kind in simple:
        return simple[kind]
    if kind == "localized":
        return {"type": "object", "patternProperties": {".*": {"type": "string"}}, "additionalProperties": False}
    if kind == "textMap":
        return {"type": "object", "additionalProperties": {"type": "string"}}
    if kind == "choice":
        return {"enum": list(node["values"])}
    if kind == "list":
        return {"type": "array", "items": region_schema(node["item"])}
    if kind == "record":
        return fields_schema(node["fields"])
    raise ValueError(f"unknown region type kind {kind!r}")


def fields_schema(fields):
    properties, required = {}, []
    for field in fields:
        sub = region_schema(field["type"])
        if field["required"]:
            required.append(field["name"])
            properties[field["name"]] = sub
        else:
            properties[field["name"]] = {"anyOf": [sub, {"type": "null"}]}
    return {"type": "object", "properties": properties, "required": required}


def load_json(path):
    with path.open(encoding="utf-8") as handle:
        return json.load(handle)


def load_protocol():
    methods = []
    defs = {}
    for path in sorted(PROTOCOL_DIR.glob("*.json")):
        doc = load_json(path)
        method = doc["method"]
        expected = method.replace("$/", "").replace("/", ".") + ".json"
        if path.name != expected:
            raise ValueError(f"{path.name} should be named {expected}")
        methods.append(doc)
        for name, schema in doc.get("$defs", {}).items():
            if name in defs and defs[name] != schema:
                raise ValueError(f"$defs/{name} differs between protocol files")
            defs[name] = schema
    return methods, defs


def load_regions():
    regions = []
    for path in sorted(REGIONS_DIR.glob("*.json")):
        regions.append(load_json(path))
    return regions


def generate():
    methods, defs = load_protocol()
    regions = load_regions()
    outputs = {}
    for lang in ("ts", "py"):
        gen = Gen(lang, defs)
        method_entries = []
        for doc in methods:
            base = pascal(doc["method"])
            params_name = gen.named(doc["params"], f"{base}Params")
            result_name = None
            if "result" in doc:
                result_name = gen.named(doc["result"], f"{base}Result")
            method_entries.append((doc["method"], doc["kind"], params_name, result_name))

        region_entries = []
        for region in regions:
            base = pascal(region["name"]) + f"V{region['major']}"
            args = gen.named(fields_schema(region["args"]), f"{base}Args")
            result = gen.named(fields_schema(region["result"]), f"{base}Result")
            region_entries.append((region["region"], args, result))

        outputs[lang] = render(lang, gen, method_entries, region_entries)
    return outputs


def render(lang, gen, methods, regions):
    lines = []
    if lang == "ts":
        lines.append("// Generated by tools/protocol3_types.py from doc/schema/protocol3 and doc/schema/regions.")
        lines.append("// Do not edit by hand. Build output: not committed.")
    else:
        lines.append('"""Generated by tools/protocol3_types.py from doc/schema/protocol3 and doc/schema/regions.')
        lines.append("")
        lines.append("Do not edit by hand. Build output: not committed.")
        lines.append('"""')
        lines.append("")
        lines.append("from typing import Any, Literal, NotRequired, TypedDict, Union")
    lines.append("")
    lines.extend(gen.decls)
    lines.append("")

    requests = [m for m in methods if m[1] == "request"]
    notifications = [m for m in methods if m[1] == "notification"]
    method_names = [m[0] for m in methods]
    region_ids = [r[0] for r in regions]

    if lang == "ts":
        lines.append("export type Protocol3Method = " + " | ".join(json.dumps(n) for n in method_names) + ";")
        lines.append("export type ContractRegionId = " + " | ".join(json.dumps(r) for r in region_ids) + ";")
        lines.append("")
        lines.append("export interface Protocol3Requests {")
        for method, _, params, result in requests:
            lines.append(f"  {json.dumps(method)}: {{ params: {params}; result: {result} }};")
        lines.append("}")
        lines.append("")
        lines.append("export interface Protocol3Notifications {")
        for method, _, params, _ in notifications:
            lines.append(f"  {json.dumps(method)}: {{ params: {params} }};")
        lines.append("}")
        lines.append("")
        lines.append("export interface RegionArgsByRegion {")
        for region, args, _ in regions:
            lines.append(f"  {json.dumps(region)}: {args};")
        lines.append("}")
        lines.append("")
        lines.append("export interface RegionResultsByRegion {")
        for region, _, result in regions:
            lines.append(f"  {json.dumps(region)}: {result};")
        lines.append("}")
    else:
        lines.append("Protocol3Method = Literal[" + ", ".join(json.dumps(n) for n in method_names) + "]")
        lines.append("ContractRegionId = Literal[" + ", ".join(json.dumps(r) for r in region_ids) + "]")
        lines.append("")
        for method, _, params, result in requests:
            call = pascal(method) + "Call"
            lines.append(f"{call} = TypedDict(\"{call}\", {{\"params\": {params}, \"result\": {result}}})")
        lines.append("")
        lines.append("Protocol3Requests = TypedDict(\"Protocol3Requests\", {")
        for method, _, _, _ in requests:
            lines.append(f"    {json.dumps(method)}: {pascal(method)}Call,")
        lines.append("})")
        lines.append("")
        for method, _, params, _ in notifications:
            call = pascal(method) + "Notification"
            lines.append(f"{call} = TypedDict(\"{call}\", {{\"params\": {params}}})")
        lines.append("")
        lines.append("Protocol3Notifications = TypedDict(\"Protocol3Notifications\", {")
        for method, _, _, _ in notifications:
            lines.append(f"    {json.dumps(method)}: {pascal(method)}Notification,")
        lines.append("})")
        lines.append("")
        lines.append("RegionArgsByRegion = TypedDict(\"RegionArgsByRegion\", {")
        for region, args, _ in regions:
            lines.append(f"    {json.dumps(region)}: {args},")
        lines.append("})")
        lines.append("")
        lines.append("RegionResultsByRegion = TypedDict(\"RegionResultsByRegion\", {")
        for region, _, result in regions:
            lines.append(f"    {json.dumps(region)}: {result},")
        lines.append("})")
    return "\n".join(lines) + "\n"


def main():
    outputs = generate()
    OUT_DIR.mkdir(parents=True, exist_ok=True)
    (OUT_DIR / "zt.d.ts").write_text(outputs["ts"], encoding="utf-8", newline="\n")
    (OUT_DIR / "zt_types.pyi").write_text(outputs["py"], encoding="utf-8", newline="\n")
    print(f"wrote {OUT_DIR / 'zt.d.ts'}")
    print(f"wrote {OUT_DIR / 'zt_types.pyi'}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
