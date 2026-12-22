# frozen_string_literal: true

# The part of JSON Schema that website/lineup.schema.json uses, so CI needs no gem to run it. A keyword this file
# does not know raises, rather than being skipped: a rule nobody enforces would read as one that passes.
class JsonSchema
  ANNOTATIONS = %w[$schema $id $defs title description].freeze

  def initialize(schema)
    @root = schema
  end

  # Every problem in +value+, as "path: message". Empty when it is valid.
  def errors(value, schema = @root, path = "$")
    schema.flat_map do |keyword, rule|
      next [] if ANNOTATIONS.include?(keyword) || %w[then].include?(keyword)

      check(keyword, rule, value, schema, path)
    end
  end

  private

  def check(keyword, rule, value, schema, path)
    case keyword
    when "$ref" then errors(value, resolve(rule), path)
    when "type" then type?(rule, value) ? [] : ["#{path}: must be #{Array(rule).join(' or ')}"]
    when "const" then value == rule ? [] : ["#{path}: must be #{rule.inspect}"]
    when "enum" then rule.include?(value) ? [] : ["#{path}: #{value.inspect} is not one of #{rule.join(', ')}"]
    when "allOf" then rule.flat_map { |part| errors(value, part, path) }
    when "if" then errors(value, rule, path).empty? ? errors(value, schema.fetch("then"), path) : []
    when "pattern" then !value.is_a?(String) || value.match?(Regexp.new(rule)) ? [] : ["#{path}: #{value.inspect} does not match #{rule}"]
    when "minLength" then !value.is_a?(String) || value.strip.length >= rule ? [] : ["#{path}: must not be blank"]
    when "minimum" then !value.is_a?(Numeric) || value >= rule ? [] : ["#{path}: must be at least #{rule}"]
    when "minItems" then !value.is_a?(Array) || value.length >= rule ? [] : ["#{path}: needs at least #{rule} item(s)"]
    when "uniqueItems" then !rule || !value.is_a?(Array) || value.uniq.length == value.length ? [] : ["#{path}: has a repeated item"]
    when "items" then value.is_a?(Array) ? value.each_with_index.flat_map { |item, i| errors(item, rule, "#{path}[#{i}]") } : []
    when "required", "properties", "additionalProperties", "minProperties" then value.is_a?(Hash) ? check_object(keyword, rule, value, schema, path) : []
    else raise ArgumentError, "schema keyword #{keyword.inspect} is not supported"
    end
  end

  def check_object(keyword, rule, value, schema, path)
    case keyword
    when "required" then (rule - value.keys).map { |key| "#{path}: is missing #{key.inspect}" }
    when "minProperties" then value.length >= rule ? [] : ["#{path}: needs at least #{rule} entry"]
    when "properties" then rule.flat_map { |key, part| value.key?(key) ? errors(value[key], part, "#{path}.#{key}") : [] }
    when "additionalProperties"
      extra = value.keys - schema.fetch("properties", {}).keys
      return extra.map { |key| "#{path}: has an unknown field #{key.inspect}" } if rule == false

      extra.flat_map { |key| errors(value[key], rule, "#{path}.#{key}") }
    end
  end

  def type?(names, value)
    Array(names).any? do |name|
      case name
      when "object" then value.is_a?(Hash)
      when "array" then value.is_a?(Array)
      when "string" then value.is_a?(String)
      when "integer" then value.is_a?(Integer)
      when "boolean" then [true, false].include?(value)
      else raise ArgumentError, "schema type #{name.inspect} is not supported"
      end
    end
  end

  def resolve(ref)
    ref.delete_prefix("#/").split("/").reduce(@root) { |node, key| node.fetch(key) }
  end
end
