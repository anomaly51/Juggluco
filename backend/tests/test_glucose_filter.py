from app.glucose_filter import despike

MINUTE = 60_000


def test_isolated_and_short_burst_spikes_are_removed():
    times = [index * MINUTE for index in range(30)]
    values = [180.0] * 30
    values[8] = 540.0
    values[15], values[16], values[17] = 480.0, 470.0, 60.0
    filtered = despike(times, values)
    assert max(abs(value - 180.0) for value in filtered) < 1.0


def test_sustained_low_is_kept():
    times = [index * MINUTE for index in range(40)]
    values = [150.0] * 15 + [50.0] * 12 + [150.0] * 13
    filtered = despike(times, values)
    assert min(filtered) < 60.0


def test_steady_rise_has_no_lag_inside_the_series():
    times = [index * MINUTE for index in range(40)]
    values = [100.0 + 2.0 * index for index in range(40)]
    filtered = despike(times, values)
    for index in range(8, 32):
        assert abs(filtered[index] - values[index]) < 0.5


def test_sparse_or_short_series_is_returned_as_is():
    assert despike([0, MINUTE], [100.0, 300.0]) == [100.0, 300.0]
    assert despike([], []) == []
