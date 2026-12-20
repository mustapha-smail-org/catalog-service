UPDATE event_occurrences SET end_date = end_date + INTERVAL '1 day' WHERE end_date IS NOT NULL AND end_date < start_date;
