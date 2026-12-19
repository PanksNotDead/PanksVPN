package sub

import (
	"testing"

	"github.com/mhsanaei/3x-ui/v3/internal/database/model"
)

func TestPanksWdttOnly(t *testing.T) {
	if !panksWdttOnly(model.Client{Comment: "panks:p=wdtt;s=a.example.com"}) {
		t.Fatal("WDTT-only client shows VLESS")
	}
	if panksWdttOnly(model.Client{Comment: "panks:p=vless"}) || panksWdttOnly(model.Client{}) {
		t.Fatal("ordinary client lost VLESS")
	}
}

func TestWdttName(t *testing.T) {
	got := applyRemarkToLink("wdtt://connect?v=1&host=a.com&name=WDTT+a.com&password=x", "🇫🇮 Тест (БС)")
	want := "wdtt://connect?v=1&host=a.com&password=x&name=%F0%9F%87%AB%F0%9F%87%AE%20%D0%A2%D0%B5%D1%81%D1%82%20%28%D0%91%D0%A1%29"
	if got != want {
		t.Fatalf("got %s", got)
	}
}
