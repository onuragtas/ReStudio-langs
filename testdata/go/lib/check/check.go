// Package check has code that the gopls analyzers and golangci-lint report.
// The LSP probe case gopls-analyses records the diagnostics of this file.
package check

import (
	"errors"
	"strings"
)

// Point is a position.
type Point struct{ X, Y int }

// Upper returns name in upper case.
func Upper(name string) string {
	strings.ToUpper(name) // SA4017: the result is not used.
	return repeat(strings.ToUpper(name), 1)
}

// repeat returns text. unusedparams reports count, because the function is not exported.
func repeat(text string, count int) string {
	return text
}

// Parse returns an error for an empty text.
func Parse(text string) error {
	var err error
	if text == "" {
		err := errors.New("empty text") // shadow: this err hides the outer err.
		return err
	}
	return err
}

// Length returns the length of the text that p points to.
func Length(p *string) int {
	if p == nil {
		return len(*p) // nilness: p is nil here.
	}
	return len(*p)
}

// Move changes a copy of the point.
func Move(p Point) {
	p.X = 1 // unusedwrite: the code never reads p.X.
}
