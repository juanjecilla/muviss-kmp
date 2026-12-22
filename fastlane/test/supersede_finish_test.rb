# A pending supersede mark is finished by the daily ramp too (#1544), not only by the next production change. The ramp
# reads production (read-only on Play) and runs the same `finalize-superseded` the upload and promote lanes run. These
# tests read the workflow and the Fastfile as data: the step's place, the job's permissions, and the lane's reads.
#   ruby fastlane/test/supersede_finish_test.rb
require "minitest/autorun"
require "yaml"

REPO = File.expand_path("../..", __dir__)

class SupersedeFinishTest < Minitest::Test
  RAMP_STEP = "Raise the rollout if it is due"
  FINISH_STEP = "Finish a pending supersede mark"

  def ramp_job
    YAML.load_file(File.join(REPO, ".github/workflows/play-rollout-ramp.yml")).dig("jobs", "ramp")
  end

  def steps
    ramp_job.fetch("steps")
  end

  def finish_step
    found = steps.select { |s| s["name"] == FINISH_STEP }
    assert_equal 1, found.size, "the ramp has exactly one step that finishes a pending mark"
    found.first
  end

  def lane(name)
    fastfile = File.read(File.join(REPO, "fastlane/Fastfile"))
    body = fastfile[/^  lane :#{name} do\n.*?^  end\n/m]
    assert body, "the #{name} lane exists"
    body
  end

  def test_the_finish_step_runs_after_the_raise_and_the_lane_it_calls_exists
    names = steps.map { |s| s["name"] }
    assert_operator names.index(FINISH_STEP), :>, names.index(RAMP_STEP), "it comes after the raise"
    assert_includes finish_step["run"], "fastlane android finish_superseded"
  end

  def test_the_finish_step_is_non_fatal_so_it_cannot_hold_the_release_issue_close
    assert_includes finish_step["run"], "::warning::", "a failed read warns; the next run finishes the mark"
    assert_includes finish_step["run"], "|| echo"
  end

  def test_the_ramp_job_gets_no_new_permission
    top = YAML.load_file(File.join(REPO, ".github/workflows/play-rollout-ramp.yml"))["permissions"]
    assert_equal({ "contents" => "read", "issues" => "write", "actions" => "read" }, top)
  end

  def test_the_finish_lane_only_reads_production_and_finalizes
    body = lane("finish_superseded")
    assert_includes body, 'google_play_track_version_codes(track: "production"'
    assert_includes body, 'release_promote("finalize-superseded"'
    %w[upload_to_play_store supply promote_track update_track_rollout].each do |write|
      refute_includes body, write, "the lane changes nothing on Play, so it does not call #{write}"
    end
  end
end
