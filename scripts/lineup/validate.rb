# frozen_string_literal: true

# Validates Lineup files. The shape is website/lineup.schema.json; what a schema cannot say is here: unique ids,
# titles on every shelf but a builtin one, real dates, sets that exist, and charts TMDB has for the media type.
# The app skips a shelf it cannot read, so a mistake would only show as a missing shelf: this is where it fails.
require "json"
require_relative "json_schema"
require_relative "window"

class LineupValidator
  ROOT = File.expand_path("../..", __dir__)
  SCHEMA = JSON.parse(File.read(File.join(ROOT, "website/lineup.schema.json")))
  # The published file, and the copy the app ships for its first offline launch.
  DEFAULT_FILES = %w[website/public/lineup/v1.json feature/search/data/lineup/bundled.json].freeze
  MOVIE_ONLY = %w[upcoming now_playing].freeze
  TV_ONLY = %w[airing_today on_the_air].freeze
  # Below this the app hides a shelf (DiscoverShelves.MIN_TITLES).
  MIN_TITLES = 6

  def errors(file)
    lineup = JSON.parse(File.read(file))
    found = JsonSchema.new(SCHEMA).errors(lineup)
    # The checks below read fields the schema has just vouched for.
    return found unless found.empty?

    shelves = lineup["shelves"]
    repeated = shelves.map { |s| s["id"] }.tally.select { |_, n| n > 1 }.keys
    repeated.map { |id| "shelf id #{id.inspect} is used twice" } + shelves.flat_map { |s| shelf_errors(s, file).map { |e| "#{s['id']}: #{e}" } }
  rescue JSON::ParserError => e
    ["is not JSON: #{e.message.lines.first&.strip}"]
  end

  # The shelf's titles, from the shelf or from its set file.
  def self.items(source, file)
    source["items"] || JSON.parse(File.read(File.join(File.dirname(file), source["setRef"])))["items"]
  end

  private

  def shelf_errors(shelf, file)
    source = shelf["source"]
    [
      ("needs a title" if source["kind"] != "builtin" && !shelf.key?("title")),
      LineupWindow.problem(shelf),
    ].compact + source_errors(source, file)
  end

  def source_errors(source, file)
    case source["kind"]
    when "titles" then titles_errors(source, file)
    when "chart"
      wrong = source["mediaType"] == "movie" ? TV_ONLY : MOVIE_ONLY
      wrong.include?(source["chart"]) ? ["TMDB has no #{source['chart']} chart for #{source['mediaType']}"] : []
    when "discover" then discover_errors(source)
    else []
    end
  end

  def discover_errors(source)
    dates = source["filters"].values_at("releasedOnOrAfter", "releasedOnOrBefore").compact
      .reject { |date| LineupWindow.parse(date, false) }.map { |date| "#{date.inspect} is not a real date" }
    # The app skips such a shelf: TMDB ignores a film's network and would answer with any film.
    dates + (source["filters"].key?("networkIds") && source["mediaType"] != "tv" ? ["only tv has networkIds"] : [])
  end

  def titles_errors(source, file)
    return ["needs either items or setRef"] unless source.key?("items") ^ source.key?("setRef")

    if source.key?("setRef")
      set = File.join(File.dirname(file), source["setRef"])
      return ["#{source['setRef']} does not exist"] unless File.file?(set)

      found = JsonSchema.new(SCHEMA).errors(JSON.parse(File.read(set)), SCHEMA.dig("$defs", "set"), source["setRef"])
      return found unless found.empty?
    end
    items = self.class.items(source, file)
    repeated = items.map { |i| i.values_at("mediaType", "tmdbId") }.tally.select { |_, n| n > 1 }.keys
    repeated.map { |type, id| "#{type} #{id} is listed twice" } +
      (items.length < MIN_TITLES ? ["has #{items.length} titles; the app hides a shelf with fewer than #{MIN_TITLES}"] : [])
  end
end

if $PROGRAM_NAME == __FILE__
  live = ARGV.delete("--live")
  files = ARGV.empty? ? LineupValidator::DEFAULT_FILES.map { |f| File.join(LineupValidator::ROOT, f) }.select { |f| File.file?(f) } : ARGV
  abort "::error::no Lineup file to check" if files.empty?
  failed = files.reject do |file|
    found = LineupValidator.new.errors(file)
    if found.empty? && live
      require_relative "live"
      check = LineupLiveCheck.new
      found = check.errors(file)
      check.warnings.each { |w| puts "::warning::#{file}: #{w}" }
    end
    found.each { |e| puts "::error::#{file}: #{e}" }
    puts "ok: #{file}" if found.empty?
    found.empty?
  end
  exit 1 unless failed.empty?
end
