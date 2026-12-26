# ci.yml keeps what is needed to diagnose two intermittent failures: an iOS UI smoke
# failure leaves its xcresult behind (#784), and a hung metadata compile fails its own
# step instead of running into the job limit (#1387).
require "minitest/autorun"
require "yaml"

class CiHangDiagnosticsTest < Minitest::Test
  JOBS = YAML.load_file(File.expand_path("../../../.github/workflows/ci.yml", __dir__))["jobs"]

  def smoke_steps
    JOBS["ios"]["steps"].select { |s| s["run"].to_s.include?("xcodebuild test-without-building") }
  end

  def upload
    JOBS["ios"]["steps"].find { |s| s["name"] == "Upload the UI test results" }
  end

  def bundle_paths
    smoke_steps.map { |s| s["run"][/-resultBundlePath "\$RUNNER_TEMP\/([^"]+)"/, 1] }
  end

  def test_each_smoke_run_writes_its_own_result_bundle
    assert_equal 2, smoke_steps.size
    refute_includes bundle_paths, nil
    # xcodebuild refuses a result bundle path that already exists.
    assert_equal bundle_paths.uniq, bundle_paths
  end

  def test_the_bundles_are_uploaded_after_a_failure
    refute_nil upload, "no step uploads the UI test results"
    assert_equal "failure()", upload["if"]
    dir = upload["with"]["path"][/\A\$\{\{ runner\.temp \}\}\/(.+)\z/, 1]
    bundle_paths.each { |path| assert_equal dir, File.dirname(path.to_s) }
    steps = JOBS["ios"]["steps"]
    assert_operator steps.index(upload), :>, steps.index(smoke_steps.last)
  end

  def test_the_metadata_compile_is_bounded_below_the_job
    step = JOBS["build"]["steps"].find { |s| s["name"] == "Compile shared source sets (metadata klibs)" }
    refute_nil step["timeout-minutes"], "the step has no limit of its own"
    assert_operator step["timeout-minutes"], :<, JOBS["build"]["timeout-minutes"]
  end
end
