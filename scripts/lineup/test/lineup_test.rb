require "minitest/autorun"
require "open3"
require "tmpdir"
require "yaml"
require_relative "../validate"
require_relative "../live"
require_relative "../needs_deploy"

ROOT = LineupValidator::ROOT

class LineupValidatorTest < Minitest::Test
  def errors_for(*shelves, sets: {})
    Dir.mktmpdir do |dir|
      sets.each do |path, body|
        FileUtils.mkdir_p(File.dirname(File.join(dir, path)))
        File.write(File.join(dir, path), JSON.generate(body))
      end
      File.write(File.join(dir, "v1.json"), JSON.generate("schemaVersion" => 1, "shelves" => shelves))
      LineupValidator.new.errors(File.join(dir, "v1.json"))
    end
  end

  def shelf(source, extra = {})
    { "id" => "a-shelf", "category" => "charts", "title" => { "en" => "A shelf" }, "source" => source }.merge(extra)
  end

  def chart(extra = {})
    shelf({ "kind" => "chart", "chart" => "top_rated", "mediaType" => "movie" }, extra)
  end

  def films(ids)
    ids.map { |id| { "mediaType" => "movie", "tmdbId" => id } }
  end

  def sample(name)
    LineupValidator.new.errors(File.join(ROOT, "docs/samples/lineup", name))
  end

  def test_the_samples_the_app_renders_whole_are_valid
    assert_equal [], sample("v1.json")
    assert_equal [], sample("edge/year-wrap.json")
  end

  def test_the_samples_the_app_has_to_skip_are_refused
    %w[unknown-kind invalid-shelves higher-major too-few-titles].each { |name| refute_empty sample("edge/#{name}.json"), name }
  end

  def test_a_file_that_is_not_json_is_refused
    Dir.mktmpdir do |dir|
      File.write(File.join(dir, "v1.json"), "{")
      assert_match(/is not JSON/, LineupValidator.new.errors(File.join(dir, "v1.json")).first)
    end
  end

  def test_a_repeated_id_is_refused
    assert_equal ['shelf id "a-shelf" is used twice'], errors_for(chart, chart)
  end

  def test_only_a_builtin_shelf_may_go_without_a_title
    assert_equal [], errors_for(shelf({ "kind" => "builtin", "name" => "forYou" }).except("title"))
    assert_equal ["a-shelf: needs a title"], errors_for(chart.except("title"))
  end

  def test_impossible_and_half_dates_are_refused
    assert_match(/not a real MM-DD/, errors_for(chart("activeFrom" => "02-30", "activeUntil" => "03-01", "yearly" => true)).first)
    assert_match(/not a real YYYY-MM-DD/, errors_for(chart("activeFrom" => "12-01")).first)
    assert_match(/yearly needs/, errors_for(chart("activeFrom" => "12-01", "yearly" => true)).first)
    assert_match(/before activeFrom/, errors_for(chart("activeFrom" => "2026-12-02", "activeUntil" => "2026-12-01")).first)
    assert_equal [], errors_for(chart("activeFrom" => "02-29", "activeUntil" => "03-01", "yearly" => true))
  end

  def test_a_chart_tmdb_does_not_have_for_the_type_is_refused
    assert_match(/no on_the_air chart for movie/, errors_for(shelf({ "kind" => "chart", "chart" => "on_the_air", "mediaType" => "movie" })).first)
    assert_match(/no upcoming chart for tv/, errors_for(shelf({ "kind" => "chart", "chart" => "upcoming", "mediaType" => "tv" })).first)
  end

  def test_a_misspelled_filter_is_refused
    assert_match(/unknown field "keywords"/, errors_for(shelf({ "kind" => "discover", "mediaType" => "movie", "filters" => { "keywords" => [1] } })).first)
  end

  def test_titles_come_from_items_or_a_set_never_both
    both = { "kind" => "titles", "items" => films(1..6), "setRef" => "sets/x.json" }
    assert_match(/either items or setRef/, errors_for(shelf(both)).first)
    assert_match(/either items or setRef/, errors_for(shelf({ "kind" => "titles" })).first)
    assert_match(/listed twice/, errors_for(shelf({ "kind" => "titles", "items" => films([1, 1, 2, 3, 4, 5]) })).first)
  end

  def test_a_set_has_to_exist_beside_the_file_and_be_valid
    set = shelf({ "kind" => "titles", "setRef" => "sets/x.json" })
    assert_match(/does not exist/, errors_for(set).first)
    assert_match(/missing "items"/, errors_for(set, sets: { "sets/x.json" => { "schemaVersion" => 1 } }).first)
    assert_equal [], errors_for(set, sets: { "sets/x.json" => { "schemaVersion" => 1, "items" => films(1..6) } })
    refute_empty errors_for(shelf({ "kind" => "titles", "setRef" => "../secrets.json" }))
  end

  def test_an_unsupported_schema_keyword_raises_rather_than_passing
    assert_raises(ArgumentError) { JsonSchema.new({ "maxLength" => 3 }).errors("four") }
  end
end

class LineupLiveCheckTest < Minitest::Test
  def errors(source, &answer)
    Dir.mktmpdir do |dir|
      file = File.join(dir, "v1.json")
      File.write(file, JSON.generate("shelves" => [{ "id" => "a", "source" => source }]))
      LineupLiveCheck.new(get: ->(path, query) { answer.call(path, query) }).errors(file)
    end
  end

  def test_an_id_tmdb_does_not_have_is_reported
    source = { "kind" => "titles", "items" => [{ "mediaType" => "movie", "tmdbId" => 1 }, { "mediaType" => "tv", "tmdbId" => 2 }] }
    assert_equal ["a: TMDB has no tv/2"], errors(source) { |path, _| {} if path == "movie/1" }
  end

  def test_a_query_that_cannot_fill_a_shelf_is_reported
    source = { "kind" => "discover", "mediaType" => "movie", "filters" => { "keywordIds" => [7], "sort" => "rating" } }
    seen = nil
    found = errors(source) do |path, query|
      seen = query if path == "discover/movie"
      { "results" => [1, 2] }
    end
    assert_equal ["a: discover/movie returns 2 titles, too few for a shelf"], found
    assert_equal({ "sort_by" => "vote_average.desc", "with_keywords" => "7" }, seen)
  end
end

class LineupDeployTest < Minitest::Test
  DATED_CHART = { "id" => "winter-chart", "activeFrom" => "12-01", "activeUntil" => "12-26", "yearly" => true, "source" => { "kind" => "chart" } }.freeze
  POPULAR = { "id" => "popular", "source" => { "kind" => "builtin" } }.freeze

  def reader(*shelves, sets: {})
    files = { "v1.json" => { "shelves" => shelves } }.merge(sets)
    ->(path) { files[path] }
  end

  def needed?(develop, served, day)
    LineupDeploy.needed?(develop, served, Date.iso8601(day))
  end

  def test_a_dated_shelf_waits_for_its_dates
    develop, served = reader(POPULAR, DATED_CHART), reader(POPULAR)
    refute needed?(develop, served, "2026-11-29")
    # The day before: 1 December has begun in UTC+14 by 10:00 UTC on the 30th.
    assert needed?(develop, served, "2026-11-30")
    assert needed?(develop, served, "2026-12-26")
    refute needed?(develop, served, "2026-12-27")
  end

  def test_a_published_shelf_needs_no_deploy_to_start_or_end
    same = reader(POPULAR, DATED_CHART)
    %w[2026-11-30 2026-12-01 2026-12-26 2026-12-27].each { |day| refute needed?(same, same, day), day }
  end

  def test_an_edit_to_an_undated_shelf_waits_for_the_manual_run
    refute needed?(reader(DATED_CHART), reader(POPULAR, DATED_CHART), "2026-12-10")
  end

  def test_a_dated_shelf_changed_or_dropped_while_on_show_is_due
    assert needed?(reader(DATED_CHART.merge("activeUntil" => "12-24")), reader(DATED_CHART), "2026-12-10")
    assert needed?(reader(POPULAR), reader(DATED_CHART), "2026-12-10")
  end

  def test_a_dated_shelfs_set_counts_as_part_of_it
    shelf = DATED_CHART.merge("source" => { "kind" => "titles", "setRef" => "sets/x.json" })
    assert needed?(reader(shelf, sets: { "sets/x.json" => { "items" => [1] } }), reader(shelf, sets: { "sets/x.json" => { "items" => [2] } }), "2026-12-10")
  end

  def test_nothing_published_yet_is_an_empty_lineup
    refute needed?(reader(POPULAR), ->(_) {}, "2026-12-10")
    assert needed?(reader(DATED_CHART), ->(_) {}, "2026-12-10")
  end

  def test_a_window_that_wraps_the_year_end
    shelf = { "activeFrom" => "12-28", "activeUntil" => "01-05", "yearly" => true }
    shown = %w[2026-12-27 2026-12-28 2027-01-05 2027-01-06].map { |day| LineupWindow.active?(shelf, Date.iso8601(day)) }
    assert_equal [false, true, true, false], shown
  end
end

class LineupOverlayTest < Minitest::Test
  def overlay
    Dir.mktmpdir do |dir|
      source, target = File.join(dir, "develop"), File.join(dir, "site")
      FileUtils.mkdir_p([source, target])
      File.write(File.join(source, "v1.json"), '{"from":"develop"}')
      File.write(File.join(target, "v1.json"), '{"from":"main"}')
      File.write(File.join(target, "gone.json"), "{}")
      yield source if block_given?
      _, status = Open3.capture2e(File.join(ROOT, "scripts/lineup/overlay.sh"), source, target)
      [status.success?, Dir.children(target).sort, File.read(File.join(target, "v1.json"))]
    end
  end

  def test_develops_copy_replaces_the_whole_directory
    assert_equal [true, ["v1.json"], '{"from":"develop"}'], overlay
  end

  def test_anything_but_json_files_stops_the_deploy_and_leaves_the_site_alone
    left_alone = [false, ["gone.json", "v1.json"], '{"from":"main"}']
    assert_equal(left_alone, overlay { |source| File.symlink("/etc/hosts", File.join(source, "x.json")) })
    assert_equal(left_alone, overlay { |source| File.write(File.join(source, "page.html"), "<p>") })
    assert_equal(left_alone, overlay { |source| File.write(File.join(source, "v1.json"), "{") })
    assert_equal(left_alone, overlay { |source| File.delete(File.join(source, "v1.json")) })
  end
end

# The shape of the two workflows is what keeps the write permission narrow and the rest of the site main's.
class LineupWorkflowsTest < Minitest::Test
  def workflow(name)
    YAML.safe_load(File.read(File.join(ROOT, ".github/workflows/#{name}")), permitted_classes: [Date, Time], aliases: true)
  end

  def triggers(doc)
    doc.fetch("on") { doc.fetch(true) }
  end

  def test_actions_write_belongs_to_the_dispatch_job_alone
    schedule = workflow("lineup-schedule.yml")
    assert_equal ["schedule"], triggers(schedule).keys
    assert_equal({}, schedule["permissions"])
    assert_equal({ "decide" => { "contents" => "read" }, "dispatch" => { "actions" => "write" } }, schedule["jobs"].transform_values { |job| job["permissions"] })
  end

  def test_the_dispatch_job_runs_one_command_and_no_repository_code
    job = workflow("lineup-schedule.yml").dig("jobs", "dispatch")
    assert_equal "needs.decide.outputs.deploy == 'true'", job["if"]
    assert_equal(['gh workflow run deploy-pages.yml --repo "$REPO" --ref main'], job["steps"].map { |step| step["run"] })
    assert_equal [nil], job["steps"].map { |step| step["uses"] }
  end

  def test_the_overlay_runs_before_the_site_is_built
    deploy = workflow("deploy-pages.yml")
    assert_equal %w[push workflow_dispatch], triggers(deploy).keys
    names = deploy.dig("jobs", "build", "steps").map { |step| step["name"] }
    assert_operator names.index("Overlay develop's Lineup"), :<, names.index("Build")
    from_develop = deploy.dig("jobs", "build", "steps").select { |step| step.dig("with", "ref") == "develop" }
    assert_equal ["website/public/lineup"], from_develop.map { |step| step.dig("with", "sparse-checkout") }
  end
end
