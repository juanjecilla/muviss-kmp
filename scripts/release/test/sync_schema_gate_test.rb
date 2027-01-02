#!/usr/bin/env ruby
# Every build that carries the Supabase values waits for the schema gate (#1974). A sync-enabled candidate on a
# project without collection_entry.genre_ids cannot sync, so scripts/release/check-sync-schema.sh runs first, in a
# job of its own. This finds the builds by what they pass (SUPABASE_URL), so a new one cannot be added ungated.
#   ruby scripts/release/test/sync_schema_gate_test.rb
require "yaml"

ROOT = File.expand_path("../../..", __dir__)
WORKFLOWS = File.join(ROOT, ".github", "workflows")
GATE_SCRIPT = "scripts/release/check-sync-schema.sh".freeze
SECRETS = %w[SUPABASE_URL SUPABASE_ANON_KEY].freeze
# In an `if`, any of these replaces the implicit success(), so `needs` alone no longer holds the job back.
STATUS_FUNCTION = /\b(always|failure|cancelled)\s*\(/

# The builds known today, so a search that finds nothing cannot pass.
KNOWN = [
  "release-rc.yml: build", "release-rc.yml: ios",
  "release.yml: android-dispatch", "release.yml: desktop-release"
].freeze

def gate?(job)
  Array(job["steps"]).any? { |step| step["run"].to_s.include?(GATE_SCRIPT) }
end

def passes_supabase?(job)
  [job, *Array(job["steps"])].any? { |holder| holder["env"].is_a?(Hash) && holder["env"].key?("SUPABASE_URL") }
end

# Why this gate job could let an unchecked build through.
def gate_problems(job)
  step = job["steps"].find { |s| s["run"].to_s.include?(GATE_SCRIPT) }
  problems = []
  problems << "continue-on-error hides a failure" if job["continue-on-error"] || step["continue-on-error"]
  problems << "the gate step is conditional" if step["if"]
  problems << "the run line does more than run the script" unless step["run"].strip == GATE_SCRIPT
  SECRETS.each do |name|
    problems << "#{name} is not the secret the build gets" unless step.dig("env", name) == "${{ secrets.#{name} }}"
  end
  problems
end

# [name of each build that carries the Supabase values, problems] over { file => parsed workflow }.
def audit(workflows)
  carriers = workflows.select { |_, doc| doc["jobs"].values.any? { |job| passes_supabase?(job) && !gate?(job) } }.keys
  builds = []
  problems = []
  workflows.each do |file, doc|
    jobs = doc["jobs"]
    gates = jobs.select { |_, job| gate?(job) }
    gates.each { |name, job| gate_problems(job).each { |p| problems << "#{file}: #{name}: #{p}" } }
    # Called workflows are gated where they are called: on.workflow_call only ("on" parses as true).
    triggers = doc[true] || doc["on"]
    called_only = triggers.is_a?(Hash) && triggers.keys == ["workflow_call"]
    jobs.each do |name, job|
      next if gates.key?(name)

      calls = carriers.include?(File.basename(job["uses"].to_s))
      next unless calls || (passes_supabase?(job) && !called_only)

      builds << "#{file}: #{name}"
      gate = Array(job["needs"]).find { |n| gates.key?(n) }
      if gate.nil?
        problems << "#{file}: #{name} carries the Supabase values and does not need a schema gate"
      elsif job["if"].to_s.match?(STATUS_FUNCTION) && !job["if"].include?("needs.#{gate}.result == 'success' &&")
        problems << "#{file}: #{name} overrides success() and does not require needs.#{gate}.result == 'success'"
      end
    end
  end
  [builds, problems]
end

def load_workflows
  Dir[File.join(WORKFLOWS, "*.yml")].sort.to_h { |path| [File.basename(path), YAML.safe_load(File.read(path), permitted_classes: [Symbol])] }
end

builds, failures = audit(load_workflows)
missing = KNOWN - builds
failures << "no longer recognised as a build with the Supabase values: #{missing.join(', ')}" unless missing.empty?
puts "ok   every build with the Supabase values waits for the schema gate" if failures.empty?

# The check must catch what it claims to. Each mutation breaks one thing in a fresh copy.
if failures.empty?
  {
    "a build that no longer needs the gate" => ->(w) { w["release-rc.yml"]["jobs"]["ios"]["needs"] = "tag" },
    "a called build that no longer needs the gate" => ->(w) { w["release-rc.yml"]["jobs"]["build"]["needs"] = "tag" },
    "an always() build that ignores the gate's result" => lambda { |w|
      w["release.yml"]["jobs"]["desktop-release"]["if"] = "always() && needs.tag.result == 'success'"
    },
    "a gate that continues on error" => ->(w) { w["release.yml"]["jobs"]["sync-schema"]["continue-on-error"] = true },
    "a gate step that swallows the exit code" => lambda { |w|
      w["release-rc.yml"]["jobs"]["sync-schema"]["steps"].last["run"] = "#{GATE_SCRIPT} || true"
    },
    "a gate that does not get the key" => lambda { |w|
      w["release-rc.yml"]["jobs"]["sync-schema"]["steps"].last["env"].delete("SUPABASE_ANON_KEY")
    },
    "a new ungated build" => lambda { |w|
      w["website.yml"]["jobs"]["extra"] = { "steps" => [{ "env" => { "SUPABASE_URL" => "x" } }] }
    },
  }.each do |label, mutate|
    workflows = load_workflows
    mutate.call(workflows)
    if audit(workflows).last.empty?
      failures << "self-test: #{label} went unnoticed"
    else
      puts "ok   the gate check catches #{label}"
    end
  end
end

failures.each { |message| puts "FAIL #{message}" }
exit(failures.empty? ? 0 : 1)
