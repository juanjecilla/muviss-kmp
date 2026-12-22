# frozen_string_literal: true

require "date"

# A shelf's date window, read the way the app reads it: both ends inclusive, MM-DD when `yearly`, else YYYY-MM-DD.
module LineupWindow
  # Any leap year, so 02-29 is a real yearly date.
  LEAP_YEAR = 2024

  module_function

  # What is wrong with the window, or nil.
  def problem(shelf)
    from, till, yearly = shelf.values_at("activeFrom", "activeUntil", "yearly")
    return "yearly needs activeFrom and activeUntil" if yearly && !(from && till)

    wrong = [from, till].compact.find { |date| parse(date, yearly).nil? }
    return "#{wrong.inspect} is not a real #{yearly ? 'MM-DD' : 'YYYY-MM-DD'} date" if wrong

    "activeUntil is before activeFrom" if !yearly && from && till && parse(from, false) > parse(till, false)
  end

  def dated?(shelf)
    shelf.key?("activeFrom") || shelf.key?("activeUntil")
  end

  # Whether a valid window holds +day+. A yearly window that ends before it starts wraps the year end.
  def active?(shelf, day)
    from, till = shelf.values_at("activeFrom", "activeUntil")
    if shelf["yearly"]
      key = day.strftime("%m-%d")
      return from <= till ? key.between?(from, till) : key >= from || key <= till
    end
    (from.nil? || day.iso8601 >= from) && (till.nil? || day.iso8601 <= till)
  end

  def parse(date, yearly)
    return nil unless date.match?(yearly ? /\A\d{2}-\d{2}\z/ : /\A\d{4}-\d{2}-\d{2}\z/)

    Date.strptime(yearly ? "#{LEAP_YEAR}-#{date}" : date, "%Y-%m-%d")
  rescue Date::Error
    nil
  end
end
