# The per-track recording step in release-rc.yml (#1539) is guarded the way release.yml's record-production steps are:
# a validate-only run published nothing, so it records no track. Read as data, the way hotfix_path_test.rb reads workflows.
#   ruby fastlane/test/record_track_guard_test.rb
require "minitest/autorun"
require "yaml"

REPO = File.expand_path("../..", __dir__)

class RecordTrackGuardTest < Minitest::Test
  STEP = "Record the candidate's track on the release issue"

  def test_the_rc_record_track_step_does_not_record_under_validate_only
    workflow = YAML.load_file(File.join(REPO, ".github/workflows/release-rc.yml"))
    steps = workflow.dig("jobs", "record-track", "steps")
    found = steps.select { |s| s["name"] == STEP }
    assert_equal 1, found.size, "the record-track job has the recording step"
    script = found.first["run"]
    assert_includes script, "SUPPLY_VALIDATE_ONLY:-"
    assert_includes script, "record-track"
    assert_operator script.index("SUPPLY_VALIDATE_ONLY:-"), :<, script.index("record-track"), "the guard comes before the record"
  end
end
