#!/usr/bin/env ruby
# The iOS release candidate is built with the same build-time values as Android and the desktop
# installers (#1161). A TestFlight build without the TMDB key cannot search, and one without the
# Sentry DSN reports no crashes, so a key that the iOS job does not pass, or passes as a different
# expression, fails here.
#   ruby scripts/release/test/build_env_parity_test.rb
require "yaml"

ROOT = File.expand_path("../../..", __dir__)
WORKFLOWS = File.join(ROOT, ".github", "workflows")

# Android-only: the keystore, and the Sentry Gradle plugin's R8 mapping upload, which the iOS job
# does through its own dSYM step. None of these reaches the build itself.
ANDROID_ONLY = %w[
  RELEASE_STORE_FILE RELEASE_STORE_PASSWORD RELEASE_KEY_ALIAS RELEASE_KEY_PASSWORD
  SENTRY_AUTH_TOKEN SENTRY_ORG SENTRY_PROJECT
].freeze

# Build-time values the iOS build must carry, so an empty baseline cannot pass the check.
# The feedback rows (#1176): the form URLs are the compiled defaults of Remote Config's
# feature-request and bug-report keys, so a release that does not pass them ships both rows hidden.
REQUIRED = %w[TMDB_READ_TOKEN TMDB_API_KEY CONFIGCAT_SDK_KEY SENTRY_DSN SENTRY_ENVIRONMENT
              FEATURE_REQUEST_URL FEATURE_REQUEST_PROVIDER BUG_REPORT_URL].freeze

BASELINES = {
  "Android (android-release-build.yml)" => ["android-release-build.yml", "Build signed AAB"],
  "desktop (release.yml)" => ["release.yml", "Build desktop installer"],
}.freeze

IOS = ["release-rc.yml", "Archive and upload to TestFlight (internal)"].freeze

def step_env(file, step_name)
  doc = YAML.safe_load(File.read(File.join(WORKFLOWS, file)), permitted_classes: [Symbol])
  step = doc.fetch("jobs").values.flat_map { |job| Array(job["steps"]) }.find { |s| s["name"] == step_name }
  raise "no step named #{step_name.inspect} in #{file}" unless step

  step.fetch("env", {})
end

# Messages for every build-time key the baseline passes that the iOS env lacks or words differently.
def drift(label, baseline, ios)
  (baseline.keys - ANDROID_ONLY).flat_map do |key|
    if !ios.key?(key)
      ["iOS job does not pass #{key}, which #{label} passes"]
    elsif ios[key] != baseline[key]
      ["iOS job passes #{key} as #{ios[key]}, #{label} as #{baseline[key]}"]
    else
      []
    end
  end
end

failures = []
ios_env = step_env(*IOS)

BASELINES.each do |label, (file, step_name)|
  baseline = step_env(file, step_name)
  missing = REQUIRED.reject { |key| baseline.key?(key) }
  failures << "#{label} no longer passes #{missing.join(', ')}" unless missing.empty?
  drifted = drift(label, baseline, ios_env)
  failures.concat(drifted)
  puts "ok   iOS passes the build-time values #{label} passes" if drifted.empty? && missing.empty?
end

# The check must catch what it claims to: a dropped key and a changed expression both fail.
sample = step_env(*BASELINES.values.first)
raise "self-test: a dropped key went unnoticed" if drift("sample", sample, ios_env.reject { |k, _| k == "SENTRY_DSN" }).empty?
raise "self-test: a changed expression went unnoticed" if drift("sample", sample, ios_env.merge("TMDB_API_KEY" => "x")).empty?
puts "ok   the parity check catches a dropped key and a changed value"
puts "ok   each release build prints whether sync is configured before it builds"

# The train check reads whether sync is configured from the log (#1397), so each release build
# prints that line before it builds. The line names the state only, so it never echoes a value.
SYNC_NOTICE = "Note whether sync is configured".freeze

def notice_before_build?(file, build_step)
  doc = YAML.safe_load(File.read(File.join(WORKFLOWS, file)), permitted_classes: [Symbol])
  steps = doc.fetch("jobs").values.flat_map { |job| Array(job["steps"]) }
  build = steps.index { |s| s["name"] == build_step }
  notice = steps.index { |s| s["name"] == SYNC_NOTICE }
  !build.nil? && !notice.nil? && notice < build
end

[*BASELINES.values, IOS].each do |file, step_name|
  next if notice_before_build?(file, step_name)

  failures << "#{file} does not print the sync state (#{SYNC_NOTICE.inspect}) before #{step_name.inspect}"
end

failures.each { |message| puts "FAIL #{message}" }
exit(failures.empty? ? 0 : 1)
