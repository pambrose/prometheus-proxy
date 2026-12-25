package main

import (
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"testing/synctest"
)

func read(f *fridge) string {
	response := httptest.NewRecorder()
	f.ServeHTTP(response, httptest.NewRequest(http.MethodGet, "/", nil))
	return response.Body.String()
}

func checkReads(t *testing.T, f *fridge) {
	t.Helper()
	if body := read(f); !strings.Contains(body, "\ntruck_fridge_celsius ") {
		t.Errorf("The fridge's scrape has no temperature:\n%s", body)
	}
}

func TestAWorkingSensorIsRead(t *testing.T) { checkReads(t, newFridge()) }

func TestAnUnpluggedSensorPanicsUntilItsFixed(t *testing.T) {
	fridge := newFridge()
	fridge.sensor.set(unplugged)
	func() {
		defer func() {
			if recover() == nil {
				t.Error("The handler didn't panic")
			}
		}()
		read(fridge)
	}()
	fridge.sensor.set(working)
	checkReads(t, fridge)
}

func TestAStuckSensorHangsUntilItsFixed(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		fridge := newFridge()
		fridge.sensor.set(stuck)
		returned := false
		go func() {
			checkReads(t, fridge)
			returned = true
		}()
		synctest.Wait()
		if returned {
			t.Error("The handler returned with its sensor stuck")
		}
		// Asked for again, a state changes nothing
		fridge.sensor.set(stuck)
		synctest.Wait()
		if returned {
			t.Error("The handler returned though the sensor is still stuck")
		}
		fridge.sensor.set(working)
		synctest.Wait()
		if !returned {
			t.Error("The handler is still stuck, with its sensor fixed")
		}
	})
}
